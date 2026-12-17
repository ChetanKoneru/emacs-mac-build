(load-file "mac-build.bb")
(require '[clojure.test :refer [deftest is run-tests]])

(deftest cli-validation
  (is (= 3 (:jobs (mac-build/parse-options ["--jobs" "3"]))))
  (is (:dry-run (mac-build/parse-options ["--dry-run"])))
  (is (false? (:xwidgets (mac-build/parse-options []))))
  (is (true? (:xwidgets (mac-build/parse-options ["--with-xwidgets"]))))
  (is (= "custom icon.png" (:icon (mac-build/parse-options ["--icon" "custom icon.png"]))))
  (is (= 10000 (:fd-setsize (mac-build/parse-options ["--fd-setsize" "10000"]))))
  (is (= 10000 (:fd-setsize (mac-build/parse-options []))))
  (is (= 1024 (:fd-setsize (mac-build/parse-options ["--fd-setsize" "1024"]))))
  (doseq [args [["--jobs" "0"] ["--jobs" "-1"] ["--jobs" "x"]
                ["--src"] ["--src" "--dry-run"] ["--icon"]
                ["--assets" "Assets.car"] ["--asset-name" "Emacs"]
                ["--without-xwidgets"] ["--fd-setsize" "10"] ["--fd-setsize" "x"] ["--unknown"]]]
    (is (thrown? Exception (mac-build/parse-options args)))))

(deftest required-configure-options
  (let [args (set (mac-build/configure-args "/tmp/output"))]
    (is (contains? args "--with-native-compilation=aot"))
    (is (contains? args "--without-xwidgets"))
    (is (not (contains? args "--with-xwidgets"))))
  (let [args (set (mac-build/configure-args "/tmp/output" {:xwidgets true}))]
    (is (contains? args "--with-xwidgets"))
    (is (not (contains? args "--without-xwidgets"))))
  (let [args (set (mac-build/configure-args "/tmp/output"))]
    (is (contains? args "--enable-mac-self-contained"))
    (is (contains? args "--enable-mac-app=/tmp/output"))
    (is (contains? args "--bindir=/tmp/output/Emacs.app/Contents/MacOS/bin"))))

(deftest sha-options
  (let [sha (apply str (repeat 40 "a"))]
    (is (= sha (:sha (mac-build/parse-options ["--sha" (clojure.string/upper-case sha)]))))
    (is (nil? (:src (mac-build/parse-options ["--sha" sha]))))
    (is (= "https://example.invalid/emacs" (:repo (mac-build/parse-options ["--repo" "https://example.invalid/emacs" "--sha" sha]))))
    (doseq [args [["--sha"] ["--sha" "main"] ["--sha" "abc123"]
                  ["--sha" (apply str (repeat 40 "g"))] ["--repo"]
                  ["--src" "/tmp/source"]]]
      (is (thrown? Exception (mac-build/parse-options args))))
    (is (nil? (:sha (mac-build/parse-options []))))))

(deftest managed-source-checkout
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-checkout-test-"})
        repository (str (babashka.fs/path dir "upstream"))
        workspace (str (babashka.fs/path dir "workspace"))
        src (str (babashka.fs/path workspace "emacs-source"))
        command! mac-build/command!
        calls (atom [])]
    (try
      (babashka.fs/create-dirs repository)
      (babashka.fs/create-dirs workspace)
      (babashka.fs/create-dirs (babashka.fs/path workspace "assets"))
      (babashka.fs/copy "assets/macos-startup.el" (babashka.fs/path workspace "assets/macos-startup.el"))
      (babashka.fs/copy "assets/macos-loader.h" (babashka.fs/path workspace "assets/macos-loader.h"))
      (mac-build/capture "git" "-C" repository "init" "-q")
      (spit (str (babashka.fs/path repository "README-mac")) "first revision")
      (mac-build/capture "git" "-C" repository "add" ".")
      (mac-build/capture "git" "-C" repository "-c" "user.name=Fixture" "-c" "user.email=fixture@example.invalid"
                         "-c" "commit.gpgsign=false" "commit" "-qm" "first")
      (let [first-sha (mac-build/capture "git" "-C" repository "rev-parse" "HEAD")]
        (with-redefs [mac-build/root workspace
                      mac-build/command! (fn [opts cwd env & argv]
                                           (swap! calls conj (vec argv))
                                           (apply command! opts cwd env argv))]
          (let [plan (with-out-str (mac-build/source-info! {:dry-run true}))]
            (is (clojure.string/includes? plan mac-build/default-repository))
            (is (clojure.string/includes? plan "clone"))
            (is (not (babashka.fs/exists? src))))
          (is (= {:source src :revision first-sha} (mac-build/source-info! {:repo (str "file://" repository)})))
          (reset! calls [])
          (is (= first-sha (:revision (mac-build/source-info! {}))))
          (is (empty? @calls))
          (is (thrown? Exception (mac-build/source-info! {:repo "https://example.invalid/other"})))
          ;; A new upstream commit must not change the reused checkout's HEAD.
          (spit (str (babashka.fs/path repository "README-mac")) "second revision")
          (mac-build/capture "git" "-C" repository "add" ".")
          (mac-build/capture "git" "-C" repository "-c" "user.name=Fixture" "-c" "user.email=fixture@example.invalid"
                             "-c" "commit.gpgsign=false" "commit" "-qm" "second")
          (let [second-sha (mac-build/capture "git" "-C" repository "rev-parse" "HEAD")]
            (is (= first-sha (:revision (mac-build/source-info! {}))))
            (is (= second-sha (:revision (mac-build/source-info! {:sha second-sha}))))
            (is (= first-sha (mac-build/capture "git" "-C" src "rev-parse" "HEAD")))
            (is (= second-sha (:revision (mac-build/source-info! {:sha second-sha}))))
            (let [stage (mac-build/snapshot! {} src (str (babashka.fs/path workspace "build")) second-sha {})]
              (is (= "second revision" (slurp (str (babashka.fs/path stage "README-mac")))))))
          (spit (str (babashka.fs/path src "README-mac")) "local changes")
          (is (thrown? Exception (mac-build/source-info! {})))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest failed-clone-cleans-up
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-clone-failure-"})]
    (try
      (with-redefs [mac-build/root (str dir)
                    mac-build/command! (fn [_ _ _ & argv]
                                         (babashka.fs/create-dirs (last argv))
                                         (throw (ex-info "clone failed" {})))]
        (is (thrown? Exception (mac-build/source-info! {}))))
      (is (empty? (babashka.fs/list-dir dir)))
      (finally (babashka.fs/delete-tree dir)))))

(deftest failed-icon-download-cleans-up
  (let [download (atom nil)]
    (with-redefs [mac-build/command! (fn [_ _ _ & argv]
                                     (reset! download (nth argv (- (count argv) 2)))
                                     (spit @download "partial download")
                                     (throw (ex-info "download failed" {})))]
      (is (thrown? Exception (mac-build/download-icon! {} "https://example.invalid/icon.png" {}))))
    (is (some? @download))
    (is (not (babashka.fs/exists? @download)))))

(deftest compiler-configuration
  (is (= "-I/tmp/include -O2" (mac-build/compiler-flags "-I/tmp/include" {})))
  (is (= "-g -O0" (mac-build/compiler-flags "-g -O0" {})))
  (is (= "-O2" (mac-build/compiler-flags nil {})))
  (is (= "-O3" (mac-build/compiler-flags "-O3" {})))
  (is (= "-O" (mac-build/compiler-flags "-O" {})))
  (is (clojure.string/includes? (mac-build/compiler-flags "" {:fd-setsize 10000})
                               "-DFD_SETSIZE=10000 -D_DARWIN_UNLIMITED_SELECT"))
  (is (= "-O2 -DFD_SETSIZE=10000 -D_DARWIN_UNLIMITED_SELECT"
         (mac-build/compiler-flags nil (mac-build/parse-options []))))
  (is (= "-O2 -DFD_SETSIZE=1024 -D_DARWIN_UNLIMITED_SELECT"
         (mac-build/compiler-flags nil (mac-build/parse-options ["--fd-setsize" "1024"]))))
  (is (:pipe2-fallback (mac-build/sdk-options "26.2" "27.0")))
  (is (not (:pipe2-fallback (mac-build/sdk-options "27.2" "27.3")))))

(deftest build-library-path-is-independent-of-the-parent-environment
  (let [dir (babashka.fs/canonicalize (babashka.fs/create-temp-dir {:prefix "emacs-build-env-"}))
        prefix #(str (babashka.fs/path dir %))
        gcc-lib (str (babashka.fs/path dir "gcc/lib/gcc/16"))
        jit-lib (str (babashka.fs/path dir "libgccjit/lib/gcc/16"))
        emutls (str (babashka.fs/path gcc-lib "apple-darwin"))
        tree (prefix "tree-sitter@0.25")
        cpp (str "-I" tree "/include -DNAME=\"a b\" -isystem '/custom include'")
        ld (str "-L" tree "/lib -framework Cocoa -framework Quartz -Xlinker -rpath -Xlinker /custom/lib")
        inherited {"LIBRARY_PATH" "/Applications/Emacs.app/Contents/Frameworks/gcc/lib:/unrelated/sdk"
                   "PKG_CONFIG_PATH" "/unrelated/pkgconfig"
                   "CPPFLAGS" cpp "LDFLAGS" ld "CFLAGS" "-O3"
                   "PATH" "/personal/bin:/usr/bin:/personal/bin"}]
    (try
      (babashka.fs/create-dirs emutls)
      (spit (str (babashka.fs/path emutls "libemutls_w.a")) "fixture")
      (with-redefs [mac-build/brew-prefix prefix]
        (let [env (mac-build/build-environment {:fd-setsize 10000}
                                              {:gcc-lib gcc-lib :jit-lib jit-lib} inherited)]
          (is (= (clojure.string/join ":" [gcc-lib jit-lib emutls]) (env "LIBRARY_PATH")))
          (is (not (clojure.string/includes? (env "PKG_CONFIG_PATH") "/unrelated/pkgconfig")))
          (is (= 1 (get (frequencies (babashka.process/tokenize (env "CPPFLAGS")))
                        (str "-I" tree "/include"))))
          (is (= 1 (get (frequencies (babashka.process/tokenize (env "LDFLAGS")))
                        (str "-L" tree "/lib"))))
          (is (clojure.string/ends-with? (env "CPPFLAGS") cpp))
          (is (clojure.string/ends-with? (env "LDFLAGS") ld))
          (is (clojure.string/starts-with? (env "CFLAGS") "-O3 "))
          (is (= 1 (get (frequencies (clojure.string/split (env "PATH") #":")) "/personal/bin")))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest build-commands-remove-implicit-toolchain-overrides
  (let [variables ["CPATH" "C_INCLUDE_PATH" "CPLUS_INCLUDE_PATH" "OBJC_INCLUDE_PATH"
                   "GCC_EXEC_PREFIX" "COMPILER_PATH" "LIBRARY_PATH" "LD_LIBRARY_PATH" "LD_RUN_PATH"
                   "PKG_CONFIG_PATH" "PKG_CONFIG_LIBDIR" "PKG_CONFIG_SYSROOT_DIR"
                   "PKG_CONFIG_SYSTEM_INCLUDE_PATH" "PKG_CONFIG_SYSTEM_LIBRARY_PATH"
                   "DYLD_LIBRARY_PATH" "DYLD_FRAMEWORK_PATH" "DYLD_INSERT_LIBRARIES"
                   "DYLD_PRINT_LIBRARIES" "DYLD_FUTURE_TEST"]
        inherited (merge (zipmap variables (repeat "/bad/build-input"))
                         {"HOME" "/fixture/home" "PATH" "/fixture/bin" "KEEP_ME" "preserved"
                          "SDKROOT" "/selected/sdk"})
        overrides {"LIBRARY_PATH" "/selected/gcc" "PKG_CONFIG_PATH" "/selected/pkgconfig"}]
    (is (= (merge (select-keys inherited ["HOME" "PATH" "KEEP_ME" "SDKROOT"]) overrides)
           (emacs-mac-build.build-env/command-environment inherited overrides)))
    (with-redefs [babashka.process/shell (fn [opts & _] opts)]
      (let [options (mac-build/command! {} "/fixture" overrides "/usr/bin/true")]
        (is (= (emacs-mac-build.build-env/command-environment (System/getenv) overrides) (:env options)))
        (is (not (contains? options :extra-env)))))))

(deftest all-tool-wrappers-filter-a-stray-loader-override
  (let [parent {"DYLD_LIBRARY_PATH" "/stray/library/path" "CPATH" "/stray/include"
                "HOME" "/fixture/home" "SDKROOT" "/selected/sdk"}
        expected (dissoc parent "DYLD_LIBRARY_PATH" "CPATH")
        environment emacs-mac-build.build-env/command-environment
        calls (atom [])]
    (with-redefs [emacs-mac-build.build-env/command-environment
                  (fn [overrides] (environment parent overrides))
                  babashka.process/shell
                  (fn [opts & _] (swap! calls conj opts) {:out ""})]
      (doseq [[label run] [["builder capture" #(mac-build/capture "/usr/bin/true")]
                           ["builder command" #(mac-build/command! {} "/fixture" {} "/usr/bin/true")]
                           ["bundle capture" #((ns-resolve 'emacs-mac-build.bundle 'capture) "/usr/bin/true")]
                           ["bundle command" #((ns-resolve 'emacs-mac-build.bundle 'command!) "/usr/bin/true")]
                           ["packaging metadata" #((ns-resolve 'emacs-mac-build.packaging 'install-privacy!) "/fixture/Emacs.app")]]]
        (reset! calls [])
        (run)
        (is (seq @calls) label)
        (is (every? #(= expected (:env %)) @calls) label)))))

(deftest real-child-observes-filtered-environment
  (let [bb (str (babashka.fs/which "bb"))
        inherited {"DYLD_LIBRARY_PATH" "/x" "CPATH" "/bad/include" "KEEP_ME" "preserved"}
        run (fn [env]
              (clojure.edn/read-string
               (:out (babashka.process/shell
                      {:env env :out :string :err :string :shutdown nil}
                      bb "-e"
                      "(prn (mapv #(System/getenv %) [\"DYLD_LIBRARY_PATH\" \"CPATH\" \"KEEP_ME\" \"LIBRARY_PATH\"]))"))))]
    ;; The unfiltered child must see DYLD_LIBRARY_PATH, so macOS stripping it
    ;; during launch cannot make the filtered assertion pass accidentally.
    (is (= ["/x" "/bad/include" "preserved" nil] (run inherited)))
    (is (= [nil nil "preserved" "/selected/gcc"]
           (run (emacs-mac-build.build-env/command-environment
                 inherited {"LIBRARY_PATH" "/selected/gcc"}))))))

(deftest gcc-version-match
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-gcc-test-"})
        gcc (babashka.fs/path dir "gcc")
        jit (babashka.fs/path dir "jit")]
    (try
      (doseq [prefix [gcc jit]]
        (babashka.fs/create-dirs (babashka.fs/path prefix "lib/gcc/16"))
        (babashka.fs/create-sym-link (babashka.fs/path prefix "lib/gcc/current") "16"))
      (is (= "16" (:major (mac-build/toolchain (str gcc) (str jit)))))
      ;; Homebrew can install a physical current directory alongside the numeric one.
      (babashka.fs/delete (babashka.fs/path gcc "lib/gcc/current"))
      (babashka.fs/create-dirs (babashka.fs/path gcc "lib/gcc/current"))
      (is (= "16" (:major (mac-build/toolchain (str gcc) (str jit)))))
      (babashka.fs/delete (babashka.fs/path jit "lib/gcc/current"))
      (babashka.fs/create-dirs (babashka.fs/path jit "lib/gcc/15"))
      (babashka.fs/create-sym-link (babashka.fs/path jit "lib/gcc/current") "15")
      (is (thrown? Exception (mac-build/toolchain (str gcc) (str jit))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest command-arguments-and-failure
  (is (= "a b;$HOME" (mac-build/capture "/usr/bin/printf" "%s" "a b;$HOME")))
  (is (thrown? Exception (mac-build/capture "/usr/bin/false"))))

(deftest dry-run-does-not-execute
  (let [target (str (babashka.fs/path (babashka.fs/temp-dir) (str (random-uuid))))]
    (mac-build/command! {:dry-run true} "/tmp" {} "/usr/bin/touch" target)
    (is (not (babashka.fs/exists? target)))))

(deftest macho-detection
  (is (emacs-mac-build.bundle/mach-o? "/usr/bin/true"))
  (is (not (emacs-mac-build.bundle/mach-o? "mac-build.bb"))))

(deftest snapshot-protection
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-build-test-"})]
    (try
      (let [plan (with-out-str
                   (mac-build/snapshot! {:dry-run true} "/source" (str dir) "revision-a" {}))
            stamp (str (babashka.fs/path dir ".source-preview/source.edn"))]
        (is (clojure.string/includes? plan (str "+ write " (pr-str stamp))))
        (is (< (.indexOf plan (str "+ write " (pr-str stamp)))
               (.indexOf plan (str "\"mv\" " (pr-str stamp))))))
      (is (empty? (babashka.fs/list-dir dir)))
      (babashka.fs/create-dirs (babashka.fs/path dir "source"))
      (is (thrown? Exception
                   (mac-build/snapshot! {} "/source" (str dir) "revision-a" {})))
      (spit (str (babashka.fs/path dir "source.edn"))
            (pr-str (mac-build/snapshot-identity "/source" (str dir) "revision-a" {})))
      (is (thrown? Exception
                   (mac-build/snapshot! {} "/source" (str dir) "revision-b" {})))
      (is (thrown? Exception
                   (mac-build/snapshot! {} "/source" (str dir) "revision-a" {"CFLAGS" "-O0"})))
      (is (thrown? Exception
                   (mac-build/snapshot! {:xwidgets true} "/source" (str dir) "revision-a" {})))
      (is (= (babashka.fs/path dir "source")
             (mac-build/snapshot! {} "/source" (str dir) "revision-a" {})))
      (spit (str (babashka.fs/path dir "source.edn"))
            (pr-str (dissoc (mac-build/snapshot-identity "/source" (str dir) "revision-a" {})
                            :ignored-environment)))
      (is (thrown? Exception
                   (mac-build/snapshot! {} "/source" (str dir) "revision-a" {})))
      (finally (babashka.fs/delete-tree dir)))))

(deftest snapshot-failures-leave-no-partial-build
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-snapshot-test-"})
        repository (str (babashka.fs/path dir "repository"))
        build (str (babashka.fs/path dir "build"))
        source (babashka.fs/path build "source")
        stamp (babashka.fs/path build "source.edn")
        command! mac-build/command!
        write! spit]
    (try
      (babashka.fs/create-dirs repository)
      (babashka.fs/create-dirs build)
      (mac-build/capture "git" "-C" repository "init" "-q")
      (spit (str (babashka.fs/path repository "tracked.txt")) "complete snapshot")
      (mac-build/capture "git" "-C" repository "add" "tracked.txt")
      (mac-build/capture "git" "-C" repository "-c" "user.name=Fixture" "-c" "user.email=fixture@example.invalid"
                         "-c" "commit.gpgsign=false" "commit" "-qm" "fixture")
      (doseq [failure [:archive :unpack :stamp-write :stamp-publish]]
        (with-redefs [mac-build/command!
                      (fn [opts cwd env & argv]
                        (if (and (= failure :unpack) (= "tar" (first argv)))
                          (do
                            (spit (nth argv 2) "invalid tar archive")
                            (apply command! opts cwd env argv))
                          (apply command! opts cwd env argv)))
                      clojure.core/spit
                      (fn [file contents & options]
                        (if (and (= failure :stamp-write)
                                 (= "source.edn" (str (babashka.fs/file-name file))))
                          (throw (ex-info "simulated stamp write failure" {}))
                          (apply write! file contents options)))]
          ;; An existing directory at the final stamp path makes its publication fail.
          (when (= failure :stamp-publish)
            (babashka.fs/create-dirs stamp)
            (spit (str (babashka.fs/path stamp "keep")) "existing stamp directory"))
          (is (thrown? Exception
                       (mac-build/snapshot! {} repository build
                                            (if (= failure :archive) "missing-revision" "HEAD") {}))))
        (when (= failure :stamp-publish)
          (is (= "existing stamp directory" (slurp (str (babashka.fs/path stamp "keep")))))
          (babashka.fs/delete-tree stamp))
        (is (empty? (babashka.fs/list-dir build)) (str failure " left a partial snapshot"))
        (mac-build/snapshot! {} repository build "HEAD" {})
        (is (= "complete snapshot" (slurp (str (babashka.fs/path source "tracked.txt")))))
        (is (babashka.fs/regular-file? stamp))
        (is (= #{"source" "source.edn"} (set (map #(str (babashka.fs/file-name %)) (babashka.fs/list-dir build)))))
        ;; A refused rebuild must leave the previously completed snapshot intact.
        (is (thrown? Exception (mac-build/snapshot! {} repository build "different-revision" {})))
        (is (= "complete snapshot" (slurp (str (babashka.fs/path source "tracked.txt")))))
        (babashka.fs/delete-tree source)
        (babashka.fs/delete stamp))
      (finally (babashka.fs/delete-tree dir)))))

(deftest bundle-helper-relocation
  (let [app (babashka.fs/create-temp-dir {:prefix "emacs-bundle-test-"})
        helpers (babashka.fs/path app "Contents/MacOS/libexec")
        target (babashka.fs/path app "Contents/Resources/libexec")]
    (try
      (babashka.fs/create-dirs (babashka.fs/path helpers "arch.1"))
      (babashka.fs/create-dirs (babashka.fs/parent target))
      (spit (str (babashka.fs/path helpers "arch.1/Emacs.pdmp")) "dump")
      (mac-build/prepare-bundle! {} app {})
      (is (babashka.fs/sym-link? helpers))
      (is (= (babashka.fs/canonicalize helpers) (babashka.fs/canonicalize target)))
      (mac-build/prepare-bundle! {} app {})
      (is (= "dump" (slurp (str (babashka.fs/path helpers "arch.1/Emacs.pdmp")))))
      (finally (babashka.fs/delete-tree app)))))

(deftest custom-artwork
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-icon-test-"})
        app (babashka.fs/path dir "Emacs.app")
        resources (babashka.fs/path app "Contents/Resources")
        plist (str (babashka.fs/path app "Contents/Info.plist"))
        input (str (babashka.fs/path dir "custom icon.png"))
        icon (str (babashka.fs/path resources "Emacs.icns"))
        assets (str (babashka.fs/path resources "Assets.car"))
        properties #(cheshire.core/parse-string
                     (mac-build/capture "/usr/bin/plutil" "-convert" "json" "-o" "-" plist))]
    (try
      (babashka.fs/create-dirs resources)
      (with-open [out (clojure.java.io/output-stream input)]
        (.write out (.decode (java.util.Base64/getDecoder)
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aC1cAAAAASUVORK5CYII=")))
      (spit plist "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>CFBundleIconFile</key><string>Old</string><key>CFBundleIconName</key><string>Old</string><key>CFBundleIcons</key><dict/></dict></plist>")
      (spit assets "original asset catalog")
      (let [before (slurp plist)]
        (mac-build/apply-artwork! {} app {})
        (is (= before (slurp plist)))
        (is (= "original asset catalog" (slurp assets))))
      (is (thrown? Exception (mac-build/validate-artwork {:icon (str dir "/missing.png")})))
      (is (thrown? Exception (mac-build/validate-artwork {:icon assets})))
      (mac-build/apply-artwork! (mac-build/validate-artwork {:icon input}) app {})
      (is (= "icns" (subs (slurp icon :encoding "ISO-8859-1") 0 4)))
      (is (= "Emacs" (get (properties) "CFBundleIconFile")))
      (is (not (contains? (properties) "CFBundleIconName")))
      (is (not (contains? (properties) "CFBundleIcons")))
      (is (not (babashka.fs/exists? assets)))
      (let [copy (str (babashka.fs/path dir "copied icon.icns"))]
        (babashka.fs/copy icon copy)
        (mac-build/apply-artwork! {:icon copy} app {})
        (is (= (slurp copy :encoding "ISO-8859-1") (slurp icon :encoding "ISO-8859-1"))))
      (let [download (babashka.fs/path dir "downloaded-icon")
            expected (slurp icon :encoding "ISO-8859-1")]
        (babashka.fs/copy icon download)
        (spit icon "old icon")
        (with-redefs [mac-build/download-icon! (fn [& _] download)]
          (mac-build/apply-artwork! {:icon "https://example.invalid/icon.icns?version=1"} app {}))
        (is (not (babashka.fs/exists? download)))
        (is (= expected (slurp icon :encoding "ISO-8859-1"))))
      (let [before [(slurp plist) (slurp icon :encoding "ISO-8859-1")]]
        (mac-build/apply-artwork! {} app {})
        (is (= before [(slurp plist) (slurp icon :encoding "ISO-8859-1")]))
        (mac-build/apply-artwork! {:icon input :dry-run true} app {})
        (is (= before [(slurp plist) (slurp icon :encoding "ISO-8859-1")])))
      (let [fresh (babashka.fs/path dir "not-built.app")]
        (mac-build/apply-artwork! {:icon input :dry-run true} fresh {})
        (is (not (babashka.fs/exists? fresh))))
      (let [jpeg (str (babashka.fs/path dir "icon.jpg"))
            rectangle (str (babashka.fs/path dir "rectangle.png"))]
        (mac-build/capture "/usr/bin/sips" "-s" "format" "jpeg" "-z" "32" "32" input "--out" jpeg)
        (mac-build/apply-artwork! {:icon jpeg} app {})
        (is (= "icns" (subs (slurp icon :encoding "ISO-8859-1") 0 4)))
        (mac-build/capture "/usr/bin/sips" "-z" "16" "32" input "--out" rectangle)
        (is (thrown? Exception (mac-build/validate-artwork {:icon rectangle})))
        (is (thrown? Exception (mac-build/image->icns! {} rectangle icon {}))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest remote-icon-validation-and-download-plan
  (let [url "https://icons.example.invalid/emacs.png?version=1"
        calls (atom [])]
    (is (= url (:icon (mac-build/validate-artwork {:icon url}))))
    (doseq [invalid ["ftp://icons.example.invalid/emacs.png"
                     "http://icons.example.invalid/emacs.png"
                     "file:///tmp/emacs.png"
                     "https:///emacs.png"]]
      (is (thrown? Exception (mac-build/validate-artwork {:icon invalid}))))
    (with-redefs [mac-build/command! (fn [_ _ _ & argv] (swap! calls conj (vec argv)))]
      (mac-build/download-icon! {:dry-run true} url {})
      (is (= [["/usr/bin/curl" "--fail" "--location"
               "--connect-timeout" "15" "--max-time" "120" "--max-filesize" "20M"
               "--proto" "=https" "--proto-redir" "=https"
               "--output" (str (babashka.fs/path mac-build/root "build/icon-download-preview"))
               url]]
             @calls)))))

(deftest invalid-remote-icns-is-rejected-before-app-changes
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-invalid-icns-"})
        app (babashka.fs/path dir "Emacs.app")
        resources (babashka.fs/path app "Contents/Resources")
        plist (str (babashka.fs/path app "Contents/Info.plist"))
        download (str (babashka.fs/path dir "download"))
        icon (str (babashka.fs/path resources "Emacs.icns"))]
    (try
      (babashka.fs/create-dirs resources)
      (spit plist "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict/></plist>")
      (spit icon "original icon")
      (doseq [contents ["<html>Not an icon</html>" "icns"]]
        (spit download contents)
        (with-redefs [mac-build/download-icon! (fn [& _] (babashka.fs/path download))]
          (is (thrown-with-msg? Exception
                               (re-pattern (str "^--icon is not a valid ICNS file: "
                                                (java.util.regex.Pattern/quote download) "$"))
                               (mac-build/apply-artwork! {:icon "https://example.invalid/icon.icns"} app {}))))
        (is (= "original icon" (slurp icon)))
        (is (not (babashka.fs/exists? download))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest remote-icon-dry-run-does-not-require-a-download
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-remote-icon-dry-run-"})
        app (babashka.fs/path dir "not-built.app")
        url "https://icons.example.invalid/emacs.png"]
    (try
      (doseq [icon-url [url "https://icons.example.invalid/emacs.icns"]]
        (is (nil? (mac-build/apply-artwork! {:icon icon-url :dry-run true} app {}))))
      (is (not (babashka.fs/exists? app)))
      (finally (babashka.fs/delete-tree dir)))))

(deftest sign-before-execution-and-restore-after-failure
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-finalize-test-"})
        events (atom [])
        calls (atom 0)
        app (str (babashka.fs/path dir "build/Emacs.app"))
        source (str (babashka.fs/path dir "build/source"))]
    (try
      (with-redefs [mac-build/root (str dir)
                    mac-build/sign! (fn [& _] (swap! events conj :sign))
                    mac-build/verify! (fn [& _]
                                        (swap! events conj :verify)
                                        (when (= 3 (swap! calls inc))
                                          (throw (ex-info "probe failed" {}))))
                    mac-build/verify-native-compiler! (fn [& _] nil)
                    mac-build/command! (fn [_ _ _ & args] (swap! events conj (vec args)))]
        (is (thrown? Exception (mac-build/verify-installed! {} app source {} "/opt/homebrew"))))
      (is (= :sign (first @events)))
      (is (= [["mv" (str (babashka.fs/path dir "build/source-hidden")) source]
              ["mv" (str (babashka.fs/path dir "build/Emacs-relocated.app")) app]]
             (take-last 2 @events)))
      (finally (babashka.fs/delete-tree dir)))))

(deftest no-app-seal-still-repairs-executable
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-unsealed-test-"})
        app (babashka.fs/path dir "Emacs.app")
        executable (str (babashka.fs/path app "Contents/MacOS/Emacs"))
        external (babashka.fs/path dir "external")
        library (str (babashka.fs/path external "libfixture.dylib"))
        bundled (str (babashka.fs/path app "Contents/Frameworks/libfixture.dylib"))
        thin (str (babashka.fs/path dir "thin.dylib"))
        detached (str (babashka.fs/path dir "unsigned-main"))
        source (str (babashka.fs/path dir "main.c"))]
    (try
      (babashka.fs/create-dirs (babashka.fs/parent executable))
      (babashka.fs/create-dirs external)
      (spit source "int fixture(void) { return 42; }")
      (mac-build/capture "/usr/bin/clang" "-dynamiclib" "-Wl,-headerpad_max_install_names"
                         "-Wl,-install_name,@rpath/libfixture.dylib" source "-o" thin)
      (mac-build/capture "/usr/bin/lipo" "-create" "-fat64" thin "-output" library)
      (spit source "extern int fixture(void); int main(void) { return fixture() != 42; }")
      (mac-build/capture "/usr/bin/clang" "-Wl,-headerpad_max_install_names" source library
                         (str "-Wl,-rpath," external) "-o" detached)
      ;; Signing a main binary inside .app would seal the app during fixture setup.
      (doseq [file [library detached]]
        (mac-build/capture "/usr/bin/codesign" "--force" "--sign" "-" file)
        (mac-build/capture "/usr/bin/codesign" "--verify" "--strict" file))
      (babashka.fs/copy detached executable {:copy-attributes true})
      (is (= 1 (:libraries (emacs-mac-build.bundle/bundle! {} app {}))))
      (is (clojure.string/includes? (mac-build/capture "/usr/bin/otool" "-L" executable)
                                   "@loader_path/../Frameworks/libfixture.dylib"))
      (babashka.fs/copy executable detached {:replace-existing true :copy-attributes true})
      (doseq [file [bundled detached]]
        (is (thrown? Exception (mac-build/capture "/usr/bin/codesign" "--verify" "--strict" file))))
      (mac-build/sign! {:no-sign true} app {})
      ;; codesign treats an in-app main as the app itself. Verify the exact repaired
      ;; bytes outside that app context, since --no-sign intentionally omits its seal.
      (babashka.fs/copy executable detached {:replace-existing true :copy-attributes true})
      (is (= (seq (java.nio.file.Files/readAllBytes (babashka.fs/path executable)))
             (seq (java.nio.file.Files/readAllBytes (babashka.fs/path detached)))))
      (doseq [file [bundled detached]]
        (is (= "" (mac-build/capture "/usr/bin/codesign" "--verify" "--strict" file))))
      (babashka.fs/delete-tree external)
      (is (= "" (mac-build/capture executable)))
      (is (not (babashka.fs/exists? (babashka.fs/path app "Contents/_CodeSignature/CodeResources"))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest app-seal-signs-real-binaries-and-launchers
  (let [dir (babashka.fs/create-temp-dir {:prefix "emacs-sealed-test-"})
        app (babashka.fs/path dir "Emacs.app")
        executable (str (babashka.fs/path app "Contents/MacOS/Emacs"))
        launcher (str (babashka.fs/path app "Contents/MacOS/Emacs.sh"))
        command (str (babashka.fs/path app "Contents/MacOS/bin/emacs"))
        external (babashka.fs/path dir "external")
        library (str (babashka.fs/path external "libfixture.dylib"))
        bundled (str (babashka.fs/path app "Contents/Frameworks/libfixture.dylib"))
        source (str (babashka.fs/path dir "main.c"))]
    (try
      (babashka.fs/create-dirs (babashka.fs/parent command))
      (babashka.fs/create-dirs external)
      (spit (str (babashka.fs/path app "Contents/Info.plist"))
            "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>CFBundleExecutable</key><string>Emacs</string><key>CFBundleIdentifier</key><string>org.example.emacs-signing-fixture</string><key>CFBundleName</key><string>Emacs</string><key>CFBundlePackageType</key><string>APPL</string><key>CFBundleVersion</key><string>1.0</string></dict></plist>")
      (spit launcher "#!/bin/sh\nexec \"$(dirname \"$0\")/Emacs\" \"$@\"\n")
      (spit command "#!/bin/sh\nexec \"$(dirname \"$0\")/../Emacs.sh\" \"$@\"\n")
      (mac-build/capture "/bin/chmod" "+x" launcher command)
      (spit source "int fixture(void) { return 42; }")
      (mac-build/capture "/usr/bin/clang" "-dynamiclib" "-Wl,-headerpad_max_install_names"
                         "-Wl,-install_name,@rpath/libfixture.dylib" source "-o" library)
      (spit source "extern int fixture(void); int main(void) { return fixture() != 42; }")
      (mac-build/capture "/usr/bin/clang" "-Wl,-headerpad_max_install_names" source library
                         (str "-Wl,-rpath," external) "-o" executable)
      (is (= 1 (:libraries (emacs-mac-build.bundle/bundle! {} app {}))))
      (is (thrown? Exception (mac-build/capture "/usr/bin/codesign" "--verify" "--deep" "--strict" (str app))))
      ;; Exercise the production app-sealing branch, including script xattr signatures.
      (mac-build/sign! {} app {})
      (is (babashka.fs/regular-file? (babashka.fs/path app "Contents/_CodeSignature/CodeResources")))
      (is (= "" (mac-build/capture "/usr/bin/codesign" "--verify" "--deep" "--strict" (str app))))
      (doseq [file [executable bundled launcher command]]
        (is (= "" (mac-build/capture "/usr/bin/codesign" "--verify" "--strict" file))))
      (babashka.fs/delete-tree external)
      (doseq [file [executable launcher command]]
        (is (= "" (mac-build/capture file))))
      (finally (babashka.fs/delete-tree dir)))))

(load-file "test/bundle_test.clj")
(load-file "test/packaging_test.clj")
(let [{:keys [fail error]} (run-tests 'user 'emacs-mac-build.bundle-test 'emacs-mac-build.packaging-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
