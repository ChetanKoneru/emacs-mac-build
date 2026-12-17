#!/usr/bin/env bb
(ns mac-build
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [cheshire.core :as json]))

(def root (str (fs/parent (fs/absolutize *file*))))
(load-file (str (fs/path root "lib/build_env.clj")))
(load-file (str (fs/path root "lib/bundle.clj")))
(load-file (str (fs/path root "lib/packaging.clj")))
(alias 'bundle 'emacs-mac-build.bundle)
(alias 'packaging 'emacs-mac-build.packaging)
(alias 'build-env 'emacs-mac-build.build-env)

(def usage
  "Usage: bb mac-build.bb [--repo URL] [--sha SHA] [--jobs N] [--dry-run] [--no-sign]
                       [--with-xwidgets] [--icon FILE] [--fd-setsize N]

  --repo URL       Repository to clone (default: https://github.com/jdtsmith/emacs-mac).
  --sha SHA        Build this full 40-digit commit SHA (default: checkout HEAD).
  --with-xwidgets  Enable WebKit xwidgets (disabled when omitted).
  --icon FILE      Local ICNS or square PNG/JPEG icon, or an HTTPS icon URL.
  --fd-setsize N   File-descriptor capacity (default: 10000; minimum: 1024).

Builds build/Emacs.app with modules, tree-sitter, TLS, SVG, XML, WebP and
ahead-of-time native compilation. Clones into emacs-source/ when absent,
otherwise reuses that checkout without pulling. Builds a clean Git snapshot.
Reuses build/source for the same revision. Remove build/ to start fresh.
Homebrew supplies build dependencies; libraries and GCC support are bundled.")

(defn fail [message] (throw (ex-info message {})))

(defn parse-options [args]
  (loop [args args, opts {:xwidgets false
                         :fd-setsize 10000
                         :jobs (.availableProcessors (Runtime/getRuntime))}]
    (if-let [arg (first args)]
      (case arg
        "--help" (assoc opts :help true)
        "--dry-run" (recur (rest args) (assoc opts :dry-run true))
        "--no-sign" (recur (rest args) (assoc opts :no-sign true))
        "--with-xwidgets" (recur (rest args) (assoc opts :xwidgets true))
        (if (#{"--repo" "--sha" "--jobs" "--icon" "--fd-setsize"} arg)
          (let [value (second args)]
            (when (or (str/blank? value) (str/starts-with? value "--"))
              (fail (str "Missing value for " arg)))
            (recur (nnext args)
                   (assoc opts (keyword (subs arg 2))
                          (if (#{"--jobs" "--fd-setsize"} arg)
                            (let [n (if (re-matches #"[1-9][0-9]*" value)
                                      (Long/parseLong value)
                                      (fail (str arg " must be a positive integer")))]
                              (when (and (= arg "--fd-setsize") (< n 1024))
                                (fail "--fd-setsize must be at least 1024"))
                              n)
                            value))))
          (fail (str "Unknown option: " arg))))
      (do
        (when (and (:sha opts) (not (re-matches #"(?i)[0-9a-f]{40}" (:sha opts))))
          (fail "--sha must be a full 40-digit hexadecimal commit SHA"))
        (cond-> opts
          (:sha opts) (update :sha str/lower-case))))))

(defn capture [& argv]
  (str/trim (:out (apply p/shell {:out :string :err :string
                                 :env (build-env/command-environment {})} argv))))

(defn command! [opts dir env & argv]
  (println "+" (str/join " " (map pr-str argv)))
  (when-not (:dry-run opts)
    (apply p/shell {:dir (str dir) :env (build-env/command-environment env)} argv)))

(defn brew-prefix [formula]
  (let [prefix (capture "brew" "--prefix" formula)]
    (when-not (fs/directory? prefix)
      (fail (str "Missing Homebrew dependency: " formula)))
    prefix))

(defn toolchain [gcc libgccjit]
  (let [library-info (fn [prefix]
                      (let [base (fs/path prefix "lib/gcc")
                            current (fs/path base "current")]
                        (when-not (fs/directory? current)
                          (fail (str "GCC runtime directory missing: " current)))
                        (let [actual (fs/canonicalize current)
                              versions (filter #(and (fs/directory? %)
                                                     (re-matches #"\d+" (str (fs/file-name %))))
                                               (fs/list-dir base))
                              selected (or (some #(when (= actual (fs/canonicalize %)) %) versions)
                                           (last (sort-by #(Long/parseLong (str (fs/file-name %))) versions)))]
                          (when-not selected
                            (fail (str "Cannot identify GCC major version under " base)))
                          {:dir (str (fs/canonicalize selected)) :major (str (fs/file-name selected))})))
        gcc-info (library-info gcc)
        jit-info (library-info libgccjit)
        gcc-lib (:dir gcc-info)
        jit-lib (:dir jit-info)
        major (:major gcc-info)]
    (when-not (= major (:major jit-info))
      (fail (str "GCC/libgccjit major versions differ: " major " and " (:major jit-info))))
    {:gcc gcc :libgccjit libgccjit :major major
     :gcc-lib (str gcc-lib) :jit-lib (str jit-lib)}))

(defn compiler-flags [flags opts]
  (str/join " " (remove str/blank?
                         [flags
                          (when-not (re-find #"(?:^|\s)-O(?:[0-3sgz]|fast)?(?:\s|$)" (or flags "")) "-O2")
                          (when-let [n (:fd-setsize opts)]
                            (str "-DFD_SETSIZE=" n " -D_DARWIN_UNLIMITED_SELECT"))])))

(defn merge-build-flags [generated inherited]
  ;; Keep inherited text intact: repeated paired options such as -framework
  ;; and quoted definitions must retain their arguments and ordering.
  (let [present (set (p/tokenize (or inherited "")))]
    (str/join " " (remove str/blank?
                           (concat (remove present (distinct generated)) [inherited])))))

(defn join-build-paths [generated inherited]
  (str/join ":" (distinct (remove str/blank?
                                  (concat generated (str/split (or inherited "") #":"))))))

(defn build-environment
  ([opts tools] (build-environment opts tools (System/getenv)))
  ([opts tools inherited]
  (let [formulas ["autoconf" "automake" "pkgconf" "texinfo" "gcc" "libgccjit"
                  "gnutls" "libxml2" "tree-sitter@0.25" "librsvg" "webp"]
        prefixes (into {} (map (fn [f] [f (brew-prefix f)]) formulas))
        libraries (mapv prefixes ["gcc" "libgccjit" "gnutls" "libxml2"
                                  "tree-sitter@0.25" "librsvg" "webp"])
        gcc-lib (:gcc-lib tools)
        jit-lib (:jit-lib tools)
        emutls (sort (map #(str (fs/parent %)) (fs/glob (fs/canonicalize (prefixes "gcc")) "**/libemutls_w.a")))]
    {"CC" "/usr/bin/clang"
     "CFLAGS" (compiler-flags (get inherited "CFLAGS") opts)
     "PATH" (join-build-paths (map #(str (fs/path (prefixes %) "bin"))
                                   ["texinfo" "autoconf" "automake" "pkgconf"])
                              (get inherited "PATH"))
     "CPPFLAGS" (merge-build-flags (map #(str "-I" % "/include") libraries)
                                    (get inherited "CPPFLAGS"))
     "LDFLAGS" (merge-build-flags
                 (concat (map #(str "-L" % "/lib") libraries)
                         [(str "-L" jit-lib) (str "-L" gcc-lib)
                          "-Wl,-headerpad_max_install_names"])
                 (get inherited "LDFLAGS"))
     "LIBRARY_PATH" (join-build-paths (concat [gcc-lib jit-lib] emutls) nil)
     "PKG_CONFIG_PATH" (join-build-paths (map #(str % "/lib/pkgconfig") libraries) nil)})))

(defn configure-args
  ([build] (configure-args build {}))
  ([build opts]
   (cond-> ["./configure" "--with-mac" "--without-ns" "--enable-mac-self-contained"
   (str "--enable-mac-app=" build)
   (str "--prefix=" build "/prefix")
   (str "--bindir=" build "/Emacs.app/Contents/MacOS/bin")
   "--with-native-compilation=aot" "--with-modules" "--with-tree-sitter"
    "--with-gnutls" "--with-xml2" "--with-rsvg" "--with-webp" "--without-dbus"
    (if (:xwidgets opts) "--with-xwidgets" "--without-xwidgets")]
     (:pipe2-fallback opts) (conj "ac_cv_func_pipe2=no"))))

(defn sdk-options [host-version sdk-version]
  {:pipe2-fallback (and (= "26" (first (str/split host-version #"\.")))
                       (>= (Long/parseLong (first (str/split sdk-version #"\."))) 27))})

(def default-repository "https://github.com/jdtsmith/emacs-mac")

(defn source-info! [opts]
  (let [src (str (fs/path root "emacs-source"))
        repository (or (:repo opts) default-repository)
        present? (fs/exists? src)]
    (when-not present?
      (let [temporary (if (:dry-run opts)
                        (fs/path root ".emacs-source-preview")
                        (fs/create-temp-dir {:dir root :prefix ".emacs-source-"}))
            checkout (fs/path temporary "checkout")]
        (try
          (command! opts root {} "git" "clone" "--depth" "1" "--" repository (str checkout))
          (if (:dry-run opts)
            (command! opts root {} "mv" (str checkout) src)
            (java.nio.file.Files/move checkout (fs/path src) (into-array java.nio.file.CopyOption [])))
          (finally (when-not (:dry-run opts) (fs/delete-tree temporary))))))
    (when (or present? (not (:dry-run opts)))
      (when-not (and (fs/exists? (fs/path src ".git"))
                     (fs/regular-file? (fs/path src "README-mac")))
        (fail "emacs-source/ must be an Emacs Mac Git checkout"))
      (when (and present? (:repo opts)
                 (not= (str/replace repository #"(?:\.git)?/?$" "")
                       (str/replace (capture "git" "-C" src "remote" "get-url" "origin")
                                    #"(?:\.git)?/?$" "")))
        (fail "--repo differs from emacs-source/ origin; move emacs-source/ aside to clone another repository"))
      (when-not (str/blank? (capture "git" "-C" src "status" "--porcelain" "--untracked-files=no"))
        (fail "Source has tracked changes; commit them before creating the build snapshot")))
    (when-let [sha (:sha opts)]
      (when-not (and (or present? (not (:dry-run opts)))
                     (try (capture "git" "-C" src "cat-file" "-e" (str sha "^{commit}"))
                          true (catch Exception _ false)))
        (command! opts root {} "git" "-C" src "fetch" "--depth" "1" "origin" sha)))
    {:source src
     :revision (if (and (:dry-run opts) (not present?))
                 (or (:sha opts) "HEAD")
                 (if (and (:dry-run opts) (:sha opts))
                   (:sha opts)
                   (capture "git" "-C" src "rev-parse" "--verify" (str (or (:sha opts) "HEAD") "^{commit}"))))}))

(defn snapshot-identity
  ([src build revision env] (snapshot-identity src build revision env {}))
  ([src build revision env opts]
   {:source src :revision revision :configure (configure-args build opts)
    :startup (slurp (str (fs/path root "assets/macos-startup.el")))
    :loader-startup (slurp (str (fs/path root "assets/macos-loader.h")))
    :ignored-environment (sort (conj build-env/implicit-toolchain-variables "DYLD_*"))
    :environment (dissoc env "PATH")}))

(defn snapshot! [opts src build revision env]
  (let [dest (fs/path build "source")
        stamp (fs/path build "source.edn")
        identity (snapshot-identity src build revision env opts)]
    (if (fs/exists? dest)
      (when-not (and (fs/exists? stamp)
                     (= identity (edn/read-string (slurp (str stamp)))))
        (fail "Source revision or build configuration changed; remove build/ before rebuilding"))
      (let [temporary (if (:dry-run opts)
                        (fs/path build ".source-preview")
                        (do (fs/create-dirs build)
                            (fs/create-temp-dir {:dir build :prefix ".source-"})))
            staged-source (fs/path temporary "source")
            staged-stamp (fs/path temporary "source.edn")
            archive (fs/path temporary "source.tar")
            published? (volatile! false)]
        (try
          (command! opts root env "mkdir" "-p" (str staged-source))
          (command! opts src env "git" "archive" "--format=tar"
                    (str "--output=" archive) revision)
          (command! opts root env "tar" "-xf" (str archive) "-C" (str staged-source))
          (if (:dry-run opts)
            (do
              (command! opts root env "mv" (str staged-source) (str dest))
              (println "+ write" (pr-str (str staged-stamp)))
              (command! opts root env "mv" (str staged-stamp) (str stamp)))
            (do
              (spit (str staged-stamp) (pr-str identity))
              ;; Move exact paths: never nest into an unexpected existing directory.
              (java.nio.file.Files/move staged-source dest (into-array java.nio.file.CopyOption []))
              (vreset! published? true)
              (java.nio.file.Files/move staged-stamp stamp
                                        (into-array java.nio.file.CopyOption
                                                    [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))))
          (catch Exception e
            (when @published? (fs/delete-tree dest))
            (throw e))
          (finally (when-not (:dry-run opts) (fs/delete-tree temporary))))))
    dest))

(def runtime-check
  "(progn
     (require 'comp)
     (unless (and (fboundp 'module-load) (native-comp-available-p)
                  (treesit-available-p) (gnutls-available-p))
       (error \"Missing required runtime feature\"))
     (let* ((contents (expand-file-name \"../\" invocation-directory))
            (cache (expand-file-name \"native-lisp/\" contents)))
       (dolist (dir (list data-directory doc-directory exec-directory source-directory))
         (unless (file-in-directory-p dir contents)
           (error \"Resource outside the bundle: %s\" dir)))
       (unless (file-readable-p (expand-file-name \"src/eval.c\" source-directory))
         (error \"Bundled C sources are unavailable\"))
       (unless (and (file-directory-p cache)
                    (directory-files-recursively cache \"\\\\.eln$\"))
         (error \"Bundled AOT Lisp missing: %s\" cache))
       (unless (member cache (mapcar #'file-name-as-directory native-comp-eln-load-path))
         (error \"Bundled native Lisp absent from runtime search path: %S\"
                native-comp-eln-load-path))
       (require 'org)
       (unless (subr-native-elisp-p (symbol-function 'org-mode))
         (error \"org-mode did not load from the bundled AOT cache\"))
       (princ (format \"Emacs %s: modules, native compilation, tree-sitter, TLS, bundled AOT verified\\n\"
                      emacs-version))))")

(defn verify!
  ([opts app env] (verify! opts app env "Contents/MacOS/Emacs"))
  ([opts app env executable]
  (let [home (str (fs/path root "build/verify-home"))]
    (command! opts root env "mkdir" "-p" home)
    (command! opts root (assoc env "HOME" home "XDG_CONFIG_HOME" home "XDG_CACHE_HOME" home)
              "/usr/bin/env" "-u" "EMACSLOADPATH" "-u" "EMACSNATIVELOADPATH"
              "-u" "EMACSPATH" "-u" "EMACSDATA" "-u" "EMACSDOC"
              (str (fs/path app executable)) "-Q" "--batch" "--eval"
              (str "(unless (eq (featurep 'xwidget-internal) "
                   (if (:xwidgets opts) "t" "nil")
                   ") (error \"Unexpected xwidgets build configuration\"))")
              "--eval" runtime-check))))

(defn check-icon-image! [input]
  (let [info (capture "/usr/bin/sips" "-g" "pixelWidth" "-g" "pixelHeight" input)
        width (second (re-find #"pixelWidth: (\d+)" info))
        height (second (re-find #"pixelHeight: (\d+)" info))]
    (when-not (and width (= width height))
      (fail "--icon PNG/JPEG images must be square"))))

(defn icon-url? [value]
  (try
    (let [uri (java.net.URI. value)
          scheme (.getScheme uri)]
      (and scheme
           (= "https" (str/lower-case scheme))
           (not (str/blank? (.getHost uri)))))
    (catch Exception _ false)))

(defn icon-icns? [input]
  (let [path (if (icon-url? input) (.getPath (java.net.URI. input)) input)]
    (str/ends-with? (str/lower-case path) ".icns")))

(defn download-icon! [opts url env]
  (let [destination (if (:dry-run opts)
                      (fs/path root "build/icon-download-preview")
                      (fs/create-temp-file {:prefix "emacs-icon-"}))]
    (println "Downloading icon:" url)
    (try
      (command! opts root env "/usr/bin/curl" "--fail" "--location"
                "--connect-timeout" "15" "--max-time" "120" "--max-filesize" "20M"
                "--proto" "=https" "--proto-redir" "=https"
                "--output" (str destination) url)
      destination
      (catch Exception e
        (when-not (:dry-run opts) (fs/delete-if-exists destination))
        (throw e)))))

(defn validate-artwork [opts]
  (if-let [path (:icon opts)]
    (if (icon-url? path)
      opts
      (do
        (when-not (fs/regular-file? path)
          (fail (str "--icon requires a local file or HTTPS URL: " path)))
        (when-not (re-find #"(?i)\.(icns|png|jpe?g)$" path)
          (fail "--icon must be ICNS, PNG, or JPEG"))
        (when-not (icon-icns? path)
          (check-icon-image! path))
        (assoc opts :icon (str (fs/canonicalize path)))))
    opts))

(defn check-icon-icns! [input]
  (let [tmp (fs/create-temp-dir {:prefix "emacs-icns-check-"})]
    (try
      (capture "/usr/bin/iconutil" "-c" "iconset" (str input)
               "-o" (str (fs/path tmp "Emacs.iconset")))
      (catch Exception e
        (throw (ex-info (str "--icon is not a valid ICNS file: " input) {} e)))
      (finally (fs/delete-tree tmp)))))

(defn image->icns! [opts input output env]
  (when-not (:dry-run opts)
    (check-icon-image! input))
  (let [tmp (if (:dry-run opts) (fs/path root "build/icon-preview")
                (fs/create-temp-dir {:prefix "emacs-icon-"}))
        iconset (fs/path tmp "Emacs.iconset")]
    (try
      (command! opts root env "mkdir" "-p" (str iconset))
      (doseq [size [16 32 128 256 512], scale [1 2]]
        (let [pixels (str (* size scale))
              name (str "icon_" size "x" size (when (= scale 2) "@2x") ".png")]
          (command! opts root env "/usr/bin/sips" "-s" "format" "png" "-z" pixels pixels
                    input "--out" (str (fs/path iconset name)))))
      (command! opts root env "/usr/bin/iconutil" "-c" "icns" (str iconset) "-o" (str output))
      (finally (when-not (:dry-run opts) (fs/delete-tree tmp))))))

(defn apply-artwork! [opts app env]
  (when (:icon opts)
    (let [downloaded (when (and (:icon opts) (icon-url? (:icon opts)))
                       (download-icon! opts (:icon opts) env))]
      (try
        (let [resources (fs/path app "Contents/Resources")
              plist (str (fs/path app "Contents/Info.plist"))
              current (if (and (:dry-run opts) (not (fs/exists? plist)))
                        {} (json/parse-string (capture "/usr/bin/plutil" "-convert" "json" "-o" "-" plist)))
              icon (fs/path resources "Emacs.icns")
              assets (fs/path resources "Assets.car")]
          (when-let [input (or downloaded (:icon opts))]
            (if (icon-icns? (:icon opts))
              (do
                (when-not (:dry-run opts) (check-icon-icns! input))
                (when-not (= (fs/canonicalize input) (fs/canonicalize icon))
                  (command! opts root env "cp" input (str icon))))
              (image->icns! opts input icon env)))
          (command! opts root env "rm" "-f" (str assets))
          (doseq [key ["CFBundleIconFile" "CFBundleIconName" "CFBundleIcons" "CFBundleIconFiles"]
                  :when (contains? current key)]
            (command! opts root env "/usr/bin/plutil" "-remove" key plist))
          (command! opts root env "/usr/bin/plutil" "-insert" "CFBundleIconFile" "-string" "Emacs" plist)
          (command! opts root env "touch" (str app)))
        (finally
          (when (and downloaded (not (:dry-run opts)))
            (fs/delete-if-exists downloaded)))))))

(defn prepare-bundle! [opts app env]
  ;; codesign interprets the dotted architecture directory beneath MacOS as a bundle.
  ;; Keep its data under Resources and preserve Emacs's compiled lookup path.
  (let [helpers (fs/path app "Contents/MacOS/libexec")
        target (fs/path app "Contents/Resources/libexec")]
    (when-not (fs/sym-link? helpers)
      (when (fs/exists? target) (fail "Conflicting Resources/libexec directory"))
      (command! opts root env "mv" (str helpers) (str target))
      (command! opts root env "ln" "-s" "../Resources/libexec" (str helpers)))))

(defn verify-native-compiler! [opts app]
  (let [home (str (fs/path root "build/compiler-home"))]
    (command! opts root {} "mkdir" "-p" home)
    (command! opts root {} "/usr/bin/env" "-i" (str "HOME=" home)
              "EMACS_REINVOKED_FROM_SHELL=1"
              "PATH=/usr/bin:/bin:/usr/sbin:/sbin"
              (str app "/Contents/MacOS/Emacs") "-Q" "--batch" "--eval"
              "(progn (require 'comp) (unless (= 42 (funcall (native-compile '(lambda () 42)))) (error \"Native compiler probe failed\")) (princ \"Native compiler probe passed\\n\"))")))

(defn verify-portable! [opts app brew-root]
  (let [home (str (fs/path root "build/portable-home"))
        profile (str "(version 1)(allow default)(deny file-read* (subpath "
                     (pr-str brew-root) "))")]
    (command! opts root {} "mkdir" "-p" home)
    (command! opts root {} "/usr/bin/sandbox-exec" "-p" profile
              "/usr/bin/env" "-i" (str "HOME=" home) "EMACS_REINVOKED_FROM_SHELL=1"
              "PATH=/usr/bin:/bin:/usr/sbin:/sbin"
              (str app "/Contents/MacOS/Emacs") "-Q" "--batch" "--eval" runtime-check
              "--eval" "(progn (require 'comp) (unless (= 42 (funcall (native-compile '(lambda () 42)))) (error \"Portable compiler probe failed\")) (princ \"Native compilation passed with Homebrew access denied\\n\"))")))

(defn sign! [opts app env]
  ;; Native Lisp .eln files are Mach-O bundles too. Sign these before the app.
  (if (:dry-run opts)
    (println (if (:no-sign opts)
               "+ repair signatures on rewritten Mach-O files; skip app seal"
               "+ sign bundled Mach-O files, then Emacs.app; verify signature"))
    (do
      ;; Scripts in MacOS are nested code too; codesign stores their signature in xattrs.
      (doseq [script (when-not (:no-sign opts) ["Contents/MacOS/Emacs.sh" "Contents/MacOS/bin/emacs"])]
        (command! opts root env "/usr/bin/codesign" "--force" "--sign" "-"
                  (str (fs/path app script))))
      (doseq [file (fs/glob app "**" {:follow-links false})
              :when (and (fs/regular-file? file) (not (fs/sym-link? file))
                         (not (str/ends-with? (str file) ".o"))
                         (not= file (fs/path app "Contents/MacOS/Emacs"))
                         (bundle/mach-o? file))]
        (command! opts root env "/usr/bin/codesign" "--force" "--sign" "-" (str file)))
      (if (:no-sign opts)
        ;; Apple Silicon still requires valid signatures on rewritten code. Sign
        ;; a detached copy so codesign cannot interpret the main binary as its app.
        (let [temporary (fs/create-temp-dir {:prefix "emacs-sign-"})
              main (fs/path app "Contents/MacOS/Emacs")
              detached (fs/path temporary "Emacs")]
          (try
            (fs/copy main detached {:copy-attributes true})
            (command! opts root env "/usr/bin/codesign" "--force" "--sign" "-" (str detached))
            (fs/copy detached main {:replace-existing true :copy-attributes true})
            (finally (fs/delete-tree temporary))))
        (do
          (command! opts root env "/usr/bin/codesign" "--force" "--sign" "-" (str app))
          (command! opts root env "/usr/bin/codesign" "--verify" "--deep" "--strict" (str app)))))))

(defn verify-installed! [opts app stage env brew-root]
  ;; Rewriting Mach-O load commands invalidates signatures; repair them before exec.
  (sign! opts app env)
  (verify! opts app env)
  (verify! opts app env "Contents/MacOS/bin/emacs")
  (verify-native-compiler! opts app)
  (let [moved (fs/path root "build/Emacs-relocated.app")
        hidden (fs/path root "build/source-hidden")]
    (when (or (fs/exists? moved) (fs/exists? hidden))
      (fail "A relocation check was interrupted; restore build/source-hidden and Emacs-relocated.app first"))
    (command! opts root env "mv" (str app) (str moved))
    (try
      (command! opts root env "mv" (str stage) (str hidden))
      (try
        (verify! opts moved env)
        (verify! opts moved env "Contents/MacOS/bin/emacs")
        (verify-native-compiler! opts moved)
        (verify-portable! opts moved brew-root)
        (finally (command! opts root env "mv" (str hidden) (str stage))))
      (finally (command! opts root env "mv" (str moved) (str app))))))

(defn build! [opts]
  (when-not (= "Mac OS X" (System/getProperty "os.name")) (fail "This builder requires macOS"))
  (let [opts (merge (validate-artwork opts)
                    (sdk-options (capture "/usr/bin/sw_vers" "-productVersion")
                                 (capture "/usr/bin/xcrun" "--show-sdk-version")))
        {:keys [source revision]} (source-info! opts)
        src source
        build (str (fs/path root "build"))
        app (fs/path build "Emacs.app")]
    (when (re-find #"\s" (str root src)) (fail "Emacs configure requires paths without whitespace"))
    (let [tools (toolchain (brew-prefix "gcc") (brew-prefix "libgccjit"))
          brew-root (capture "brew" "--prefix")
          env (build-environment opts tools)
          stage (snapshot! opts src build revision env)]
      (println "Source revision:" revision)
      (println "Output:" (str app))
      (packaging/prepare-source! opts stage)
      (when-not (fs/exists? (fs/path stage "configure"))
        (command! opts stage env "./autogen.sh"))
      (apply command! opts stage env (configure-args build opts))
      (when-not (:dry-run opts)
        (let [config (slurp (str (fs/path stage "src/config.h")))]
          (doseq [feature ["HAVE_MACGUI" "MAC_SELF_CONTAINED" "HAVE_MODULES" "HAVE_NATIVE_COMP"]]
            (when-not (str/includes? config (str "#define " feature " 1"))
              (fail (str "configure did not enable " feature))))
          (when-not (= (boolean (:xwidgets opts))
                       (str/includes? config "#define HAVE_XWIDGETS 1"))
            (fail "configure did not honor the xwidgets option"))))
      ;; Pass this during dumping too: preloaded .eln paths are stored in Emacs.pdmp.
      (command! opts stage env "make" (str "-j" (:jobs opts))
                (str "ELN_DESTDIR=" app "/Contents/"))
      ;; Recreate the generated bundle so old signatures and caches cannot survive installation.
      (command! opts root env "rm" "-rf" (str app))
      (command! opts stage env "make" "install" (str "ELN_DESTDIR=" app "/Contents/"))
      (prepare-bundle! opts app env)
      (packaging/install! opts app stage)
      (apply-artwork! opts app env)
      (bundle/bundle! opts app tools)
      (verify-installed! opts app stage env brew-root)
      (when-not (:dry-run opts)
        (spit (str (fs/path build "build.edn"))
              (pr-str {:source src :revision revision
                       :configure (configure-args build opts)
                       :artwork (select-keys opts [:icon])
                       :environment (dissoc env "PATH") :signed (not (:no-sign opts))})))
      (println (if (:dry-run opts) "Dry run complete." "Build and runtime verification complete.")))))

(defn -main [& args]
  (try
    (let [opts (parse-options args)]
      (if (:help opts) (println usage) (build! opts)))
    (catch Exception e
      (binding [*out* *err*] (println "Build failed:" (ex-message e)))
      (System/exit 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
