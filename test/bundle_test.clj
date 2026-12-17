(ns emacs-mac-build.bundle-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [emacs-mac-build.bundle :as bundle]))

(defn- run [& argv]
  (str/trim (:out (apply process/shell {:out :string :err :string :shutdown nil} (map str argv)))))

(defn- path [directory name] (str (fs/path directory name)))

(defn- compile! [directory output code & args]
  (let [source (path directory (str (random-uuid) ".c"))]
    (fs/create-dirs (fs/parent output))
    (spit source code)
    (apply run "/usr/bin/clang" "-Wl,-headerpad_max_install_names"
           source "-o" output args)
    output))

(defn- temp-test [f]
  (let [directory (fs/create-temp-dir {:prefix "emacs bundle test "})]
    (try (f (str directory)) (finally (fs/delete-tree directory)))))

(defn- duplicate-rpath! [file]
  ;; ld deduplicates -rpath arguments, so construct a genuine duplicate load
  ;; command in the header padding of this disposable compiled fixture.
  (let [bytes (java.nio.file.Files/readAllBytes (fs/path file))
        buffer (.order (java.nio.ByteBuffer/wrap bytes) java.nio.ByteOrder/LITTLE_ENDIAN)
        command-count (.getInt buffer 16)
        command-size (.getInt buffer 20)]
    (loop [offset 32 remaining command-count]
      (when (zero? remaining) (throw (ex-info "Fixture has no LC_RPATH" {})))
      (let [size (.getInt buffer (+ offset 4))]
        (if (= 0x8000001c (bit-and 0xffffffff (.getInt buffer offset)))
          (do
            (System/arraycopy bytes offset bytes (+ 32 command-size) size)
            (.putInt buffer 16 (inc command-count))
            (.putInt buffer 20 (+ command-size size))
            (with-open [output (io/output-stream file)] (.write output bytes)))
          (recur (+ offset size) (dec remaining)))))))

(deftest dry-run-does-not-create-app
  (temp-test
   (fn [directory]
     (let [app (path directory "missing app.app")]
       (is (str/includes? (with-out-str (bundle/bundle! {:dry-run true} app {})) "Frameworks"))
       (is (not (fs/exists? app)))))))

(deftest duplicate-external-rpaths-are-removed
  (temp-test
   (fn [directory]
     (let [app (path directory "Duplicate.app")
           executable (path app "Contents/MacOS/Emacs")]
       (compile! directory executable "int main(void) { return 0; }" "-Wl,-rpath,/tmp/external-source")
       (duplicate-rpath! executable)
       (is (= 2 (count (re-seq #"path /tmp/external-source" (run "/usr/bin/otool" "-l" executable)))))
       (is (= 1 (:images (bundle/bundle! {} app {}))))
       (is (not (str/includes? (run "/usr/bin/otool" "-l" executable) "LC_RPATH")))))))

(deftest recursive-rpaths-helpers-and-native-lisp
  (temp-test
   (fn [directory]
     (let [external (path directory "external libs")
           app (path directory "original Emacs.app")
           leaf (path external "nested/lib leaf.dylib")
           middle (path external "lib middle.dylib")
           executable (path app "Contents/MacOS/Emacs")
           helper (path app "Contents/Helpers/helper tool")
           eln (path app "Contents/Resources/native-lisp/unit.eln")]
       (compile! directory leaf "int leaf(void) { return 7; }" "-dynamiclib"
                 "-Wl,-install_name,@rpath/lib leaf.dylib")
       (compile! directory middle "extern int leaf(void); int middle(void) { return leaf(); }"
                 "-dynamiclib" leaf "-Wl,-install_name,@rpath/lib middle.dylib")
       ;; Leaf's rpath is inherited from the executable across the middle library.
       (compile! directory executable "extern int middle(void); int main(void) { return middle() != 7; }"
                 middle (str "-Wl,-rpath," external) (str "-Wl,-rpath," external "/nested"))
       (compile! directory helper "extern int leaf(void); int main(void) { return leaf() != 7; }"
                 leaf (str "-Wl,-rpath," external "/nested"))
       (compile! directory eln "extern int leaf(void); int native_unit(void) { return leaf(); }"
                 "-bundle" leaf (str "-Wl,-rpath," external "/nested"))
       (let [result (bundle/bundle! {} app {})]
         (is (= 2 (:libraries result)))
         (is (fs/exists? (path app "Contents/Frameworks/lib leaf.dylib")))
         (is (str/includes? (run "/usr/bin/otool" "-L" eln) "@loader_path/../../Frameworks/lib leaf.dylib")))
       (fs/delete-tree external)
       (let [relocated (path directory "relocated app with spaces.app")]
         (fs/move app relocated)
         (is (= "" (run (path relocated "Contents/MacOS/Emacs"))))
         (is (= "" (run (path relocated "Contents/Helpers/helper tool"))))
         (is (= 5 (:images (bundle/audit! relocated)))))))))

(deftest cycle-and-loader-relative-dependencies
  (temp-test
   (fn [directory]
     (let [external (path directory "cycle libs")
           app (path directory "Cycle.app")
           a (path external "libA.dylib")
           b (path external "libB.dylib")
           executable (path app "Contents/MacOS/Emacs")]
       (compile! directory a "int a(void) { return 2; }" "-dynamiclib" "-Wl,-install_name,@loader_path/libA.dylib")
       (compile! directory b "extern int a(void); int b(void) { return a(); }" "-dynamiclib" a
                 "-Wl,-install_name,@loader_path/libB.dylib")
       (compile! directory a "extern int b(void); int a(void) { return 2; } int call_b(void) { return b(); }"
                 "-dynamiclib" b "-Wl,-install_name,@loader_path/libA.dylib")
       ;; The absolute link resolves libA; the cycle uses @loader_path in both directions.
       (compile! directory executable "extern int a(void); int main(void) { return a() != 2; }" a)
       (run "/usr/bin/install_name_tool" "-change" "@loader_path/libA.dylib" a executable)
       (is (= 2 (:libraries (bundle/bundle! {} app {}))))
       (fs/delete-tree external)
       (is (= "" (run executable)))))))

(deftest executable-path-follows-each-helper-context
  (temp-test
   (fn [directory]
     (let [app (path directory "Executable.app")
           library (path directory "external/libcontext.dylib")
           executable (path app "Contents/MacOS/Emacs")
           helper (path app "Contents/Helpers/deep/helper")
           code "extern int context(void); int main(void) { return context(); }"]
       (compile! directory library "int context(void) { return 0; }" "-dynamiclib")
       (compile! directory executable code library)
       (compile! directory helper code library)
       (run "/usr/bin/install_name_tool" "-change" library
            "@executable_path/../../../external/libcontext.dylib" executable)
       (run "/usr/bin/install_name_tool" "-change" library
            "@executable_path/../../../../external/libcontext.dylib" helper)
       (is (= 1 (:libraries (bundle/bundle! {} app {}))))
       (fs/delete-tree (path directory "external"))
       (is (= "" (run executable)))
       (is (= "" (run helper)))))))

(deftest gcc-support-layout-and-aliases
  (temp-test
   (fn [directory]
     (let [prefix (path directory "fake gcc")
           app (path directory "Gcc.app")
           runtime (path prefix "lib/gcc/current/libgcc_s.1.dylib")
           archive (path prefix "lib/gcc/current/gcc/test-darwin/16/libemutls_w.a")
           object (path prefix "lib/gcc/current/gcc/test-darwin/16/crt3.o")]
       (compile! directory runtime "int gcc_runtime(void) { return 1; }" "-dynamiclib")
       (fs/create-sym-link (path prefix "lib/gcc/current/libgcc_s.dylib") "libgcc_s.1.dylib")
       (compile! directory object "int startup(void) { return 1; }" "-c")
       (run "/usr/bin/ar" "rcs" archive object)
       (fs/create-dirs (path app "Contents"))
       (let [result (bundle/bundle! {} app {:gcc prefix})
             gcc (path app "Contents/Resources/gcc/lib/gcc/current")]
         (is (= 1 (:libraries result)))
         (is (fs/exists? (path gcc "gcc/test-darwin/16/libemutls_w.a")))
         (is (fs/exists? (path gcc "gcc/test-darwin/16/crt3.o")))
         (is (fs/sym-link? (path gcc "libgcc_s.dylib")))
         (is (= (fs/canonicalize (path gcc "libgcc_s.dylib"))
                (fs/canonicalize (path app "Contents/Frameworks/libgcc_s.1.dylib")))))
       (fs/delete-tree prefix)
       (is (pos? (:images (bundle/audit! app))))))))

(deftest unresolved-and-colliding-libraries-fail-before-mutation
  (temp-test
   (fn [directory]
     (let [app (path directory "Failure.app")
           executable (path app "Contents/MacOS/Emacs")
           lib (path directory "external/libmissing.dylib")]
       (compile! directory lib "int test(void) { return 0; }" "-dynamiclib")
       (compile! directory executable "extern int test(void); int main(void) { return test(); }" lib)
       (let [before (run "/usr/bin/otool" "-L" executable)]
         (fs/delete lib)
         (is (thrown-with-msg? Exception #"Unresolved Mach-O dependency" (bundle/bundle! {} app {})))
         (is (= before (run "/usr/bin/otool" "-L" executable)))
         (is (not (fs/exists? (path app "Contents/Frameworks"))))))))
  (temp-test
   (fn [directory]
     (let [app (path directory "Collision.app")
           a (path directory "a/libsame.dylib")
           b (path directory "b/libsame.dylib")]
       (compile! directory a "int a(void) { return 0; }" "-dynamiclib")
       (compile! directory b "int b(void) { return 0; }" "-dynamiclib")
       (compile! directory (path app "Contents/MacOS/Emacs")
                 "extern int a(void); int main(void) { return a(); }" a)
       (compile! directory (path app "Contents/MacOS/helper")
                 "extern int b(void); int main(void) { return b(); }" b)
       (is (thrown-with-msg? Exception #"basename collision" (bundle/bundle! {} app {})))
       (is (not (fs/exists? (path app "Contents/Frameworks"))))))))

(defn- bytes [file]
  (vec (java.nio.file.Files/readAllBytes (fs/path file))))

(deftest rewrite-failure-leaves-every-app-image-and-dependency-copy-untouched
  (temp-test
   (fn [directory]
     (let [app (path directory "NoPadding.app")
           library (path directory "external/x")
           executable (path app "Contents/MacOS/Emacs")
           deep (path app (str "Contents/Resources/" (apply str (repeat 120 "d/")) "unit.eln"))
           source (path directory "without-padding.c")]
       (compile! directory library "int value(void) { return 0; }" "-dynamiclib"
                 "-Wl,-install_name,@rpath/x")
       (compile! directory executable "extern int value(void); int main(void) { return value(); }"
                 library (str "-Wl,-rpath," (fs/parent library)))
       (fs/create-dirs (fs/parent deep))
       (spit source "extern int value(void); int unit(void) { return value(); }")
       ;; No headerpad_max_install_names: the long loader-relative replacement
       ;; must exceed the actual load-command space in a real compiled image.
       (run "/usr/bin/clang" "-bundle" "-Wl,-headerpad,0" source "-o" deep
            library (str "-Wl,-rpath," (fs/parent library)))
       (let [before {executable (bytes executable) deep (bytes deep)}
             failure (try (bundle/bundle! {} app {}) nil (catch Exception e e))]
         (is (some? failure))
         (is (str/includes? (or (some-> failure ex-message) "") "preflight"))
         (is (str/includes? (or (some-> failure ex-message) "") deep))
         (is (some? (some-> failure ex-cause)))
         (is (re-find #"headerpad|larger updated load commands"
                      (or (some-> failure ex-cause ex-message) "")))
         (is (true? (= before {executable (bytes executable) deep (bytes deep)})))
         (is (not (fs/exists? (path app "Contents/Frameworks")))))))))

(deftest all-app-symlinks-are-audited-without-following-directory-links
  (doseq [kind [:file :directory :dangling :file-cycle :directory-cycle]]
    (testing (name kind)
      (temp-test
       (fn [directory]
         (let [app (path directory "Links.app")
               resources (path app "Contents/Resources")
               external (path directory "external")
               link (path resources "link")
               executable (path app "Contents/MacOS/Emacs")
               library (path directory "runtime/libvalue.dylib")]
           (compile! directory library "int value(void) { return 0; }" "-dynamiclib")
           (compile! directory executable "extern int value(void); int main(void) { return value(); }" library)
           (fs/create-dirs resources)
           (case kind
             :file (do (spit external "ordinary resource") (fs/create-sym-link link external))
             :directory (do (fs/create-dirs external) (spit (path external "data") "data")
                            (fs/create-sym-link link external))
             :dangling (fs/create-sym-link link external)
             :file-cycle (do (fs/create-sym-link link "other")
                             (fs/create-sym-link (path resources "other") "link"))
             :directory-cycle (fs/create-sym-link link "."))
           (let [before (bytes executable)]
             (is (thrown-with-msg? Exception #"(?i)symlink" (bundle/audit! app)))
             (is (thrown-with-msg? Exception #"(?i)symlink" (bundle/bundle! {} app {})))
             (is (true? (= before (bytes executable))))
             (is (not (fs/exists? (path app "Contents/Frameworks"))))))))))
  (temp-test
   (fn [directory]
     (let [app (path directory "Internal.app")
           resources (path app "Contents/Resources")]
       (fs/create-dirs (path resources "actual"))
       (spit (path resources "actual/data") "data")
       (fs/create-sym-link (path resources "file-link") "actual/data")
       (fs/create-sym-link (path resources "dir-link") "actual")
       (is (= 0 (:images (bundle/audit! app))))
       (is (= 0 (:images (bundle/bundle! {} app {}))))))))

(defn- universal! [directory output code args-for-arch]
  (let [slices (for [arch ["arm64" "x86_64"]]
                 (let [slice (path directory (str (random-uuid) "-" arch))]
                   (apply compile! directory slice code "-arch" arch (args-for-arch arch))
                   slice))]
    (fs/create-dirs (fs/parent output))
    (apply run "/usr/bin/lipo" "-create" "-output" output (doall slices))
    output))

(deftest universal-images-preserve-shared-layout-and-reject-divergent-runpaths
  (temp-test
   (fn [directory]
     (let [app (path directory "Universal.app")
           library (path directory "shared/libcontext.dylib")
           executable (path app "Contents/MacOS/Emacs")]
       (universal! directory library "int context(void) { return 0; }"
                   (constantly ["-dynamiclib" "-Wl,-install_name,@rpath/libcontext.dylib"]))
       (universal! directory executable "extern int context(void); int main(void) { return context(); }"
                   (constantly [library (str "-Wl,-rpath," (fs/parent library))]))
       (is (= 1 (:libraries (bundle/bundle! {} app {}))))
       (fs/delete-tree (path directory "shared"))
       (is (= #{"arm64" "x86_64"} (set (str/split (run "/usr/bin/lipo" "-archs" executable) #" +"))))
       (is (= "" (run executable))))))
  (temp-test
   (fn [directory]
     (let [app (path directory "Divergent.app")
           executable (path app "Contents/MacOS/Emacs")
           libraries (into {} (for [arch ["arm64" "x86_64"]]
                                [arch (compile! directory (path directory (str arch "/libcontext.dylib"))
                                                "int context(void) { return 0; }" "-arch" arch "-dynamiclib"
                                                "-Wl,-install_name,@rpath/libcontext.dylib")]))]
       (universal! directory executable "extern int context(void); int main(void) { return context(); }"
                   (fn [arch] [(libraries arch) (str "-Wl,-rpath," (fs/parent (libraries arch)))]))
       (let [before (bytes executable)]
         (is (thrown-with-msg? Exception #"(?i)divergent universal.*layout"
                               (bundle/bundle! {} app {})))
         (is (true? (= before (bytes executable))))
         (is (not (fs/exists? (path app "Contents/Frameworks")))))))))
