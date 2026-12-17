(ns emacs-mac-build.packaging-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(load-file "lib/packaging.clj")
(require '[emacs-mac-build.packaging :as packaging])

(defn- fixture! [directory relative content]
  (let [file (fs/path directory relative)]
    (fs/create-dirs (fs/parent file))
    (spit (str file) content)
    file))

(deftest privacy-description-scope
  (let [allowed #{"NSAppleEventsUsageDescription" "NSCameraUsageDescription"
                  "NSMicrophoneUsageDescription" "NSSpeechRecognitionUsageDescription"
                  "NSDesktopFolderUsageDescription" "NSDocumentsFolderUsageDescription"
                  "NSDownloadsFolderUsageDescription" "NSNetworkVolumesUsageDescription"
                  "NSRemovableVolumesUsageDescription"}]
    (is (= allowed (set (keys packaging/privacy-descriptions))))
    (doseq [unsupported ["NSContactsUsageDescription" "NSCalendarsUsageDescription"
                         "NSLocationUsageDescription" "NSBluetoothAlwaysUsageDescription"
                         "NSSystemAdministrationUsageDescription"]]
      (is (not (contains? packaging/privacy-descriptions unsupported))))
    (is (str/starts-with? (with-out-str (packaging/install! {:dry-run true} "/absent.app" "/absent-source"))
                          (str "+ Install " (count allowed) " privacy descriptions")))))

(deftest dumped-startup-patch
  (let [dir (fs/create-temp-dir {:prefix "emacs-startup-test-"})
        original ";; (load \"startup\")\n;; (load \"macos-startup\")\n(load \"startup\")\n(load \"term/tty-colors\")\n"
        loadup (fixture! dir "lisp/loadup.el" original)]
    (try
      (fixture! dir "src/macappkit.m" "#include <config.h>\n  if (will_dump_p ())\n    return emacs_main (argc, argv);\n")
      (packaging/prepare-source! {:dry-run true} dir)
      (is (= original (slurp (str loadup))))
      (is (not (fs/exists? (fs/path dir "lisp/macos-startup.el"))))
      (packaging/prepare-source! {} dir)
      (let [patched (slurp (str loadup))]
        (is (str/starts-with? patched ";; (load \"startup\")\n;; (load \"macos-startup\")\n"))
        (is (str/includes? patched "(load \"startup\")\n(load \"macos-startup\")"))
        (is (= (slurp "assets/macos-startup.el")
               (slurp (str (fs/path dir "lisp/macos-startup.el")))))
        (doseq [hook ["after-pdump-load-hook" "before-init-hook"]]
          (is (str/includes? (slurp (str (fs/path dir "lisp/macos-startup.el")))
                             (str "(add-hook '" hook " #'macos-startup--init)"))))
        (packaging/prepare-source! {} dir)
        (is (= patched (slurp (str loadup)))))
      (doseq [invalid [";; upstream layout changed\n" "(load \"startup\")\n(load \"startup\")\n"]]
        (spit (str loadup) invalid)
        (is (thrown-with-msg? Exception #"exactly one" (packaging/prepare-source! {} dir)))
        (is (= invalid (slurp (str loadup)))))
      (finally (fs/delete-tree dir)))))

(deftest bundle-installation
  (let [dir (fs/create-temp-dir {:prefix "emacs-packaging-test-"})
        app (fs/path dir "An Emacs.app")
        source (fs/path dir "source")
        plist (fixture! app "Contents/Info.plist"
                        "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>CFBundleName</key><string>Emacs</string><key>NSMicrophoneUsageDescription</key><string>old</string></dict></plist>")
        launcher (fs/path app "Contents/MacOS/bin/emacs")
        old-target (fixture! dir "old-launcher" "do not overwrite")]
    (try
      (doseq [[file content] [["src/eval.c" "C source"] ["src/mac/app.m" "Objective-C source"]
                              ["src/mac/app.h" "header"] ["src/eval.o" "object"]
                              ["src/Emacs" "binary"] ["src/ChangeLog.1" "history"]]]
        (fixture! source file content))
      (fs/create-dirs (fs/parent launcher))
      (fs/create-sym-link launcher old-target)
      (let [before (slurp (str plist))]
        (packaging/install! {:dry-run true} app source)
        (is (= before (slurp (str plist))))
        (is (fs/sym-link? launcher)))
      (dotimes [_ 2] (packaging/install! {} app source))
      (let [properties (json/parse-string
                        (:out (process/shell {:out :string :shutdown nil} "/usr/bin/plutil"
                                             "-convert" "json" "-o" "-" (str plist))))]
        (is (= packaging/privacy-descriptions
               (select-keys properties (keys packaging/privacy-descriptions))))
        (is (= "Emacs requires permission to access the Microphone."
               (get properties "NSMicrophoneUsageDescription")))
        (is (= "Emacs" (get properties "CFBundleName"))))
      (is (fs/executable? launcher))
      (is (not (fs/sym-link? launcher)))
      (is (= "do not overwrite" (slurp (str old-target))))
      (is (= "C source" (slurp (str (fs/path app "Contents/Resources/src/eval.c")))))
      (is (= "Objective-C source" (slurp (str (fs/path app "Contents/Resources/src/mac/app.m")))))
      (is (fs/exists? (fs/path app "Contents/Resources/src/mac/app.h")))
      (doseq [file ["eval.o" "Emacs" "ChangeLog.1"]]
        (is (not (fs/exists? (fs/path app "Contents/Resources/src" file)))))
      (is (= "C source" (slurp (str (fs/path source "src/eval.c")))))
      (finally (fs/delete-tree dir)))))

(deftest launcher-symlinks-path-and-arguments
  (let [dir (fs/create-temp-dir {:prefix "emacs-cli-test-"})
        app (fs/path dir "App with spaces.app")
        launcher (fs/path app "Contents/MacOS/bin/emacs")
        binary (fixture! app "Contents/MacOS/Emacs" "#!/bin/sh\nprintf 'binary:%s\\n' \"$0\"\nprintf 'arg:%s\\n' \"$@\"\n")
        links (fs/path dir "path with spaces")
        args ["a file.el" "" "--eval" "(message \"$HOME; hi\")"]
        expected (str "binary:" (fs/canonicalize binary) "\n"
                      (apply str (map #(str "arg:" % "\n") args)))]
    (try
      (fs/create-dirs (fs/parent launcher))
      (fs/copy "assets/emacs-cli" launcher)
      (doseq [file [launcher binary]] (fs/set-posix-file-permissions file "rwxr-xr-x"))
      (fs/create-dirs links)
      (fs/create-sym-link (fs/path links "second") (fs/path "../App with spaces.app/Contents/MacOS/bin/emacs"))
      (fs/create-sym-link (fs/path links "emacs") (fs/path "second"))
      (doseq [invocation [[(str launcher)] [(str (fs/path links "emacs"))]
                          ["/bin/sh" "-c" "exec emacs \"$@\"" "launcher-test"]]]
        (is (= expected
               (:out (apply process/shell
                            {:out :string :shutdown nil :extra-env {"PATH" (str links ":/usr/bin:/bin")}}
                            (concat invocation args))))))
      (finally (fs/delete-tree dir)))))

(deftest dry-run-before-app-and-source-exist
  (let [dir (fs/create-temp-dir {:prefix "emacs-packaging-dry-test-"})
        source (fs/path dir "absent-source")
        app (fs/path dir "absent.app")]
    (try
      (packaging/prepare-source! {:dry-run true} source)
      (packaging/install! {:dry-run true} app source)
      (is (empty? (fs/list-dir dir)))
      (finally (fs/delete-tree dir)))))

(deftest native-startup-clears-loader-overrides-before-gui-initialization
  (let [dir (fs/create-temp-dir {:prefix "emacs-loader-test-"})
        source (fixture! dir "src/macappkit.m"
                         (str "#include <config.h>\n#include <stdio.h>\n#include <stdlib.h>\n"
                              "static int will_dump_p(void) { const char *n = getenv(\"FIXTURE_RUNS\"); char s[16]; snprintf(s, sizeof s, \"%d\", n ? atoi(n)+1 : 1); setenv(\"FIXTURE_RUNS\",s,1); return 0; }\n"
                              "static int emacs_main(int argc, char **argv) { if (argc < 3) return 99; printf(\"%s|%s|%s|%s|%s|%s|%s\", getenv(\"FIXTURE_RUNS\"),getenv(\"HOME\"),getenv(\"PATH\"),getenv(\"LANG\"),getenv(\"KEEP_ME\"),argv[1],argv[2]); for(int i=3;i<argc;i++) printf(\"|%s\",getenv(argv[i]) ? getenv(argv[i]) : \"unset\"); return 0; }\n"
                              "int main (int argc, char **argv)\n{\n"
                              "  if (will_dump_p ())\n    return emacs_main (argc, argv);\n"
                              "  return emacs_main(argc, argv);\n}\n"))
        binary (str (fs/path dir "fixture"))
        injection (str (fs/path dir "libprobe.dylib"))
        path-vars ["DYLD_LIBRARY_PATH" "DYLD_FRAMEWORK_PATH"
                   "DYLD_FALLBACK_LIBRARY_PATH" "DYLD_FALLBACK_FRAMEWORK_PATH"
                   "DYLD_VERSIONED_LIBRARY_PATH" "DYLD_VERSIONED_FRAMEWORK_PATH"]
        observed (into path-vars ["DYLD_PRINT_LIBRARIES" "DYLD_INSERT_LIBRARIES"
                                  "DYLD_EMACS_TEST" "DYLD_LIBRARY_PATH_EXTRA" "FIXTURE_INJECTIONS"])
        run (fn [& args] (:out (apply process/shell {:out :string :err :string :shutdown nil} args)))]
    (try
      (fixture! dir "src/config.h" "")
      (fixture! dir "lisp/loadup.el" "(load \"startup\")\n")
      (packaging/prepare-source! {} dir)
      (let [patched (slurp (str source))]
        (packaging/prepare-source! {} dir)
        (is (= patched (slurp (str source)))))
      (run "/usr/bin/clang" "-Wall" "-Wextra" "-Werror" "-I" (str (fs/path dir "src")) (str source) "-o" binary)
      (let [probe (fixture! dir "injection.c"
                            "#include <stdlib.h>\n#include <stdio.h>\n__attribute__((constructor)) static void probe(void) { const char *n=getenv(\"FIXTURE_INJECTIONS\"); char s[16]; snprintf(s,sizeof s,\"%d\",n ? atoi(n)+1 : 1); setenv(\"FIXTURE_INJECTIONS\",s,1); }\n")]
        (run "/usr/bin/clang" "-Wall" "-Wextra" "-Werror" "-dynamiclib" (str probe) "-o" injection))
      (let [diagnostics {"DYLD_PRINT_LIBRARIES" "1" "DYLD_EMACS_TEST" "preserved"
                         "DYLD_LIBRARY_PATH_EXTRA" "preserved"}]
        (doseq [{:keys [label vars runs wanted]}
                (concat [{:label :normal :vars {} :runs "1" :wanted {}}
                         {:label :diagnostics :vars diagnostics :runs "1" :wanted diagnostics}
                         {:label :injection :vars {"DYLD_INSERT_LIBRARIES" injection} :runs "1"
                          :wanted {"DYLD_INSERT_LIBRARIES" injection "FIXTURE_INJECTIONS" "1"}}
                         {:label :mixed :runs "2"
                          :vars (merge (zipmap path-vars (repeat "/not-present")) diagnostics
                                       {"DYLD_INSERT_LIBRARIES" injection})
                          :wanted (assoc diagnostics "DYLD_INSERT_LIBRARIES" injection "FIXTURE_INJECTIONS" "2")}]
                        (for [variable path-vars]
                          {:label variable :vars {variable "/not-present"} :runs "2" :wanted {}}))]
          (is (= (str runs "|/fixture home|/fixture/bin:/usr/bin:/bin|en_US.UTF-8|preserved|a file.el||"
                      (str/join "|" (map #(get wanted % "unset") observed)))
                 (apply run (concat ["/usr/bin/env" "-i" "HOME=/fixture home" "PATH=/fixture/bin:/usr/bin:/bin"
                                     "LANG=en_US.UTF-8" "KEEP_ME=preserved"]
                                    (map (fn [[k v]] (str k "=" v)) vars)
                                    [binary "a file.el" ""] observed)))
              (str label))))
      (finally (fs/delete-tree dir)))))
