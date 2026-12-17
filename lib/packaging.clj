(ns emacs-mac-build.packaging
  "Install bundle metadata, the CLI launcher and relocatable startup support."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]))

(when-not (find-ns 'emacs-mac-build.build-env)
  (load-file (str (fs/path (fs/parent (fs/absolutize *file*)) "build_env.clj"))))
(alias 'build-env 'emacs-mac-build.build-env)

(def ^:private assets-directory
  (fs/path (fs/parent (fs/parent (fs/absolutize *file*))) "assets"))

;; File editing needs protected folders/volumes; Mac-port supports Apple events
;; (mac/templates/Info.plist.in) and Continuity Camera (lisp/term/mac-win.el).
;; Retain microphone/speech for user-invoked capture and recognition in Emacs.
;; Do not advertise unrelated personal-data or device integrations speculatively.
(def privacy-descriptions
  {"NSAppleEventsUsageDescription" "A program running within Emacs would like to control other applications using Apple events."
   "NSCameraUsageDescription" "A program running within Emacs would like to use the camera."
   "NSDesktopFolderUsageDescription" "Emacs or a program running within it would like to access files in Desktop folder."
   "NSDocumentsFolderUsageDescription" "Emacs or a program running within it would like to access files in Documents folder."
   "NSDownloadsFolderUsageDescription" "Emacs or a program running within it would like to access files in Downloads folder."
   "NSMicrophoneUsageDescription" "Emacs requires permission to access the Microphone."
   "NSNetworkVolumesUsageDescription" "Emacs or a program running within it would like to access files on network volumes."
   "NSRemovableVolumesUsageDescription" "Emacs or a program running within it would like to access files on removable volumes."
   "NSSpeechRecognitionUsageDescription" "A program running within Emacs would like to use speech recognition."})

(defn patch-loadup
  "Return LOADUP with the startup asset loaded before dumping.
Reject unexpected upstream layouts instead of silently producing a broken app."
  [loadup]
  (let [anchor "(load \"startup\")"
        addition "(load \"macos-startup\")"
        anchor-pattern #"(?m)^\(load \"startup\"\)[ \t]*$"
        anchors (count (re-seq anchor-pattern loadup))
        additions (count (re-seq #"(?m)^\(load \"macos-startup\"\)[ \t]*$" loadup))]
    (when-not (= 1 anchors)
      (throw (ex-info "Expected exactly one (load \"startup\") anchor in lisp/loadup.el"
                      {:anchors anchors})))
    (when (> additions 1)
      (throw (ex-info "Multiple macos-startup loads in lisp/loadup.el" {})))
    (if (= 1 additions)
      loadup
      (str/replace-first loadup anchor-pattern (str anchor "\n" addition)))))

(defn- patch-native-startup [source]
  (let [include "#include <config.h>"
        anchor "  if (will_dump_p ())\n    return emacs_main (argc, argv);"
        header "#include \"macos-loader.h\""
        call "  macos_clean_loader_environment (argv);"
        occurrences #(count (re-seq (re-pattern (java.util.regex.Pattern/quote %)) source))]
    (when-not (and (= 1 (occurrences include)) (= 1 (occurrences anchor)))
      (throw (ex-info "Unexpected Mac-port main entry point in src/macappkit.m" {})))
    (case [(occurrences header) (occurrences call)]
      [0 0] (-> source
                (str/replace-first include (str include "\n" header))
                (str/replace-first anchor (str anchor "\n\n" call)))
      [1 1] source
      (throw (ex-info "Incomplete or duplicate Mac-port loader startup patch" {})))))

(defn prepare-source!
  "Install startup Lisp and patch loadup in STAGED-SOURCE, before building."
  [opts staged-source]
  (println "+ Install dumped macOS startup support in" (str staged-source))
  (when-not (:dry-run opts)
    (let [loadup (fs/path staged-source "lisp/loadup.el")
          native (fs/path staged-source "src/macappkit.m")
          patched (patch-loadup (slurp (str loadup)))
          native-patched (patch-native-startup (slurp (str native)))]
      (fs/copy (fs/path assets-directory "macos-startup.el")
               (fs/path staged-source "lisp/macos-startup.el") {:replace-existing true})
      (fs/copy (fs/path assets-directory "macos-loader.h")
               (fs/path staged-source "src/macos-loader.h") {:replace-existing true})
      (spit (str native) native-patched)
      (spit (str loadup) patched))))

(defn- install-privacy! [app]
  (let [plist (str (fs/path app "Contents/Info.plist"))]
    (doseq [[key description] (sort privacy-descriptions)]
      (process/shell {:out :string :err :string :shutdown nil
                      :env (build-env/command-environment {})}
                     "/usr/bin/plutil" "-replace" key "-string" description plist))))

(defn- install-launcher! [app]
  (let [target (fs/path app "Contents/MacOS/bin/emacs")]
    (fs/create-dirs (fs/parent target))
    ;; An existing install may use a symlink: replace it without following it.
    (fs/delete-if-exists target)
    (fs/copy (fs/path assets-directory "emacs-cli") target)
    (fs/set-posix-file-permissions target "rwxr-xr-x")))

(defn- install-sources! [app staged-source]
  (let [source (fs/path staged-source "src")
        target (fs/path app "Contents/Resources/src")]
    (fs/create-dirs target)
    (doseq [file (fs/glob source "**")
            :when (and (fs/regular-file? file)
                       (re-find #"\.(?:awk|c|cc|h|in|m|mk)$" (str file)))]
      (let [destination (fs/path target (fs/relativize source file))]
        (fs/create-dirs (fs/parent destination))
        (fs/copy file destination {:replace-existing true})))))

(defn install!
  "Install privacy metadata, MacOS/bin/emacs and Resources/src into APP."
  [opts app staged-source]
  (println "+ Install" (count privacy-descriptions) "privacy descriptions, CLI launcher and C sources in" (str app))
  (when-not (:dry-run opts)
    (when-not (fs/regular-file? (fs/path app "Contents/Info.plist"))
      (throw (ex-info "App Info.plist does not exist" {:app (str app)})))
    (when-not (fs/directory? (fs/path staged-source "src"))
      (throw (ex-info "Staged C source directory does not exist" {:source (str staged-source)})))
    (install-privacy! app)
    (install-launcher! app)
    (install-sources! app staged-source)))
