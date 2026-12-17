(ns emacs-mac-build.bundle
  "Relocate an app's Mach-O dependency graph without modifying its sources."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(when-not (find-ns 'emacs-mac-build.build-env)
  (load-file (str (fs/path (fs/parent (fs/absolutize *file*)) "build_env.clj"))))
(alias 'build-env 'emacs-mac-build.build-env)

(defn- fail [message data] (throw (ex-info message data)))

(defn- capture [& argv]
  (str/trim (:out (apply process/shell {:out :string :err :string :shutdown nil
                                       :env (build-env/command-environment {})}
                         (map str argv)))))

(defn- absolute [path] (str (fs/normalize (fs/absolutize path))))
(defn- real [path] (str (fs/canonicalize path)))
(defn- inside? [directory path]
  (.startsWith (fs/path (absolute path)) (fs/path (absolute directory))))
(defn- system? [path]
  (some #(inside? % path) ["/usr/lib" "/System/Library"]))

(defn- files [directory]
  (if (fs/directory? directory)
    (filter fs/regular-file? (fs/glob directory "**" {:hidden true :follow-links true}))
    []))

(defn mach-o?
  "Return whether a file starts with a thin or universal Mach-O magic value."
  [file]
  (with-open [stream (io/input-stream (str file))]
    (contains? #{[254 237 250 206] [206 250 237 254]
                 [254 237 250 207] [207 250 237 254]
                 [202 254 186 190] [190 186 254 202]
                 [202 254 186 191] [191 186 254 202]}
               (vec (repeatedly 4 #(.read stream))))))

(defn- parse-image-info [output]
  ;; Load commands, unlike `otool -L`, distinguish a dylib's own ID from links.
  ;; Parse the offset suffix rather than whitespace so filenames may contain spaces.
  (let [commands (str/split output #"(?m)^Load command \d+\s*$")]
    {:executable? (boolean (re-find #"\bEXECUTE\b" (first commands)))
     :dylib? (boolean (re-find #"\bDYLIB\b" (first commands)))
     :deps (vec (distinct
                 (keep (fn [command]
                         (when (re-find #"(?m)^\s*cmd LC_(?:LOAD_DYLIB|LOAD_WEAK_DYLIB|REEXPORT_DYLIB|LOAD_UPWARD_DYLIB|LAZY_LOAD_DYLIB)\s*$" command)
                           (second (re-find #"(?m)^\s*name (.+) \(offset \d+\)\s*$" command))))
                       commands)))
     :rpaths (vec (keep (fn [command]
                         (when (re-find #"(?m)^\s*cmd LC_RPATH\s*$" command)
                           (second (re-find #"(?m)^\s*path (.+) \(offset \d+\)\s*$" command))))
                       commands))}))

(defn- metadata-sections [output]
  (re-seq #"(?ms)^(/[^\n]+?):\n(.*?)(?=^/[^\n]+?:\n|\z)" output))

(defn- section-image [section]
  (str/replace (second section) #" \(architecture [^)]+\)$" ""))

(defn- checked-image-info [image sections]
  (let [slices (mapv (fn [section]
                       (assoc (parse-image-info (nth section 2))
                              :architecture (second (re-find #" \(architecture ([^)]+)\)$"
                                                               (second section)))))
                     sections)
        layouts (map #(dissoc % :architecture) slices)]
    (when (empty? slices)
      (fail (str "Could not read Mach-O metadata: " image) {:image image}))
    ;; install_name_tool operates on every slice at once. Do not merge one
    ;; architecture's runpath search into another's. Shared layouts work as-is;
    ;; divergent layouts require architecture-specific graph/rewrite support.
    (when (not (apply = layouts))
      (fail (str "Unsupported divergent universal Mach-O layout in " image
                 "; dependency commands and runpaths must match across architectures")
            {:image image :slices slices}))
    (assoc (first layouts) :slices slices)))

(defn- image-info [file]
  (checked-image-info file (metadata-sections (capture "/usr/bin/otool" "-hv" "-l" file))))

(defn- image-infos [images]
  ;; Thousands of AOT ELN files share this graph. Batch the tool invocation,
  ;; but retain and compare each architecture's load commands independently.
  (into {}
        (mapcat
         (fn [batch]
           (let [output (apply capture "/usr/bin/otool" "-hv" "-l" batch)
                 grouped (group-by section-image (metadata-sections output))]
             (for [image batch]
               [image (checked-image-info image (get grouped image))])))
         (partition-all 64 images))))

(defn- audited-app-files [app]
  ;; Walk the physical tree only. Following directory aliases can both hide
  ;; escaping resource links and revisit whole subtrees (or cycles).
  (let [regular (atom [])
        edges (atom {})
        add-edge! (fn [parent target link]
                    (swap! edges update parent (fnil conj []) [target link]))]
    (fs/walk-file-tree
     app
     {:follow-links false
      :pre-visit-dir (fn [directory _]
                       (let [directory (absolute directory)
                             parent (str (fs/parent directory))]
                         (when (inside? app parent)
                           (add-edge! parent directory nil)))
                       :continue)
      :visit-file
      (fn [file _]
        (if (fs/sym-link? file)
          (let [resolved (try (str (fs/real-path file))
                              (catch Exception e
                                (throw (ex-info (str "Invalid app symlink " file ": " (ex-message e))
                                                {:link (str file)} e))))]
            (when-not (inside? app resolved)
              (fail (str "App symlink escapes app: " file " -> " resolved)
                    {:link (str file) :resolved resolved}))
            (when (fs/directory? resolved)
              (add-edge! (absolute (fs/parent file)) resolved (str file))))
          (when (fs/regular-file? file) (swap! regular conj file)))
        :continue)
      :visit-file-failed (fn [file error]
                           (throw (ex-info (str "Could not audit app path: " file)
                                           {:path (str file)} error)))})
    ;; toRealPath rejects cycles within symlink targets. Directory aliases can
    ;; also form traversal cycles even when each target alone resolves cleanly.
    (let [done (atom #{})]
      (letfn [(visit! [directory active via]
                (when (contains? active directory)
                  (fail (str "App directory symlink cycle: " via)
                        {:link via :directory directory}))
                (when-not (contains? @done directory)
                  (doseq [[target link] (get @edges directory)]
                    (visit! target (conj active directory) (or link via)))
                  (swap! done conj directory)))]
        (visit! app #{} nil)))
    @regular))

(defn- expand-anchor [path loader executable]
  (cond
    (str/starts-with? path "@loader_path")
    (str (fs/parent loader) (subs path (count "@loader_path")))
    (str/starts-with? path "@executable_path")
    (str (fs/parent executable) (subs path (count "@executable_path")))
    (fs/absolute? path) path
    :else nil))

(defn- runpaths [info loader executable inherited]
  (vec
   (distinct
    (concat
     (mapcat (fn [path]
               (if (str/starts-with? path "@rpath/")
                 (map #(absolute (str % (subs path (count "@rpath")))) inherited)
                 (when-let [expanded (expand-anchor path loader executable)]
                   [(absolute expanded)])))
             (:rpaths info))
     inherited))))

(defn- resolve-link [link loader executable rpaths]
  (let [candidates (if (str/starts-with? link "@rpath/")
                     (map #(str % (subs link (count "@rpath"))) rpaths)
                     (when-let [path (expand-anchor link loader executable)] [path]))
        ;; Shared-cache system libraries commonly have no filesystem entry.
        found (first (filter #(or (system? %) (fs/regular-file? %)) candidates))]
    (when-not found
      (fail (str "Unresolved Mach-O dependency " (pr-str link) " in " loader)
            {:image loader :dependency link :executable executable
             :searched (vec candidates)}))
    (if (system? found) (absolute found) (real found))))

(defn- loader-link [loader target]
  (str "@loader_path/" (fs/relativize (fs/parent loader) target)))

(defn- gcc-files [toolchain]
  (mapcat
   (fn [prefix]
     (let [directory (fs/path prefix "lib")]
       (for [file (files directory)
             :when (re-find #"\.(?:a|o|dylib|so(?:\.\d+)*)$" (str file))]
         {:source (real file) :relative (str (fs/relativize directory file))
          :runtime? (boolean (re-find #"\.(?:dylib|so(?:\.\d+)*)$" (str file)))})))
   (distinct (keep toolchain [:gcc :libgccjit]))))

(defn- build-plan [app toolchain]
  (let [app (real app)
        framework (str (fs/path app "Contents/Frameworks"))
        gcc-root (str (fs/path app "Contents/Resources/gcc/lib"))
        roots (vec (distinct (map real (filter #(and (not (str/ends-with? (str %) ".o"))
                                                    (mach-o? %)) (audited-app-files app)))))
        metadata-cache (atom (image-infos roots))
        info (fn [source]
               (or (get @metadata-cache source)
                   (let [metadata (image-info source)]
                     (swap! metadata-cache assoc source metadata)
                     metadata)))
        main (or (some #(when (and (= "Emacs-bin" (str (fs/file-name %)))
                                   (:executable? (info %))) %) roots)
                 (some #(when (and (= "Emacs" (str (fs/file-name %)))
                                   (:executable? (info %))) %) roots)
                 (some #(when (:executable? (info %)) %) roots)
                 (str (fs/path app "Contents/MacOS/Emacs")))
        support (vec (gcc-files toolchain))
        images (atom {})
        names (atom {})
        visited (atom #{})
        links (atom {})]
    (letfn [(register! [source]
              (or (get @images source)
                  (let [target (if (inside? app source) source
                                  (str (fs/path framework (fs/file-name source))))]
                    (when-let [previous (get @names target)]
                      (when-not (= previous source)
                        (fail (str "Bundled dylib basename collision: " previous " and " source)
                              {:target target :sources [previous source]})))
                    (when (and (not= source target) (fs/exists? target)
                               (not= source (real target)))
                      (fail (str "Bundled dylib target already exists: " target)
                            {:source source :target target}))
                    (swap! names assoc target source)
                    (swap! images assoc source target)
                    target)))
            (visit! [source executable inherited ancestors]
              (let [metadata (info source)
                    paths (runpaths metadata source executable inherited)
                    context [source executable paths]]
                ;; A dependency cycle cannot contribute new dyld runpaths indefinitely.
                (when-not (or (contains? ancestors source) (contains? @visited context))
                  (swap! visited conj context)
                  (let [target (register! source)]
                    (doseq [link (:deps metadata)]
                      (let [resolved (resolve-link link source executable paths)]
                        (when-not (system? resolved)
                          (let [dependency-target (register! resolved)
                                replacement (loader-link target dependency-target)
                                key [target link]]
                            (when-let [previous (get @links key)]
                              (when-not (= previous replacement)
                                (fail (str "Dependency resolves differently between executable contexts: " link)
                                      {:image source :first previous :second replacement})))
                            (swap! links assoc key replacement)
                            (visit! resolved executable paths (conj ancestors source))))))))))]
      ;; Register bundled images first, so a collision can never overwrite an existing file.
      (doseq [source roots] (register! source))
      (let [main-paths (if (fs/regular-file? main) (runpaths (info main) main main []) [])]
        (doseq [source roots :when (:executable? (info source))]
          (visit! source source [] #{}))
        ;; Discover libraries through their real loaders before treating any
        ;; orphan dylib as a main-executable image. Helpers have their own paths.
        (doseq [source (sort-by #(if (:dylib? (info %)) 1 0) roots)
                :when (not-any? #(= source (first %)) @visited)]
          (visit! source main main-paths #{}))
        (doseq [{:keys [source runtime?]} support :when runtime?]
          (when-not (mach-o? source)
            (fail (str "GCC runtime library is not Mach-O: " source) {}))
          (visit! source main main-paths #{})))
      (reduce (fn [seen {:keys [source relative]}]
                (when-let [previous (get seen relative)]
                  (when-not (= previous source)
                    (fail (str "GCC support library collision at " relative)
                          {:sources [previous source]})))
                (assoc seen relative source)) {} support)
      {:app app :images @images :links @links :support support :gcc-root gcc-root
       :info info})))

(defn- command! [& argv]
  (apply process/shell {:out :string :err :string :shutdown nil
                        :env (build-env/command-environment {})} (map str argv)))

(defn- copy! [source target]
  (fs/create-dirs (fs/parent target))
  (fs/copy source target {:copy-attributes true})
  (command! "/bin/chmod" "u+w" target))

(defn- rewrite-image! [file target metadata image-links]
  (let [args (concat
              (when (:dylib? metadata)
                ["-id" (str "@loader_path/" (fs/file-name target))])
              (mapcat (fn [[[_ old] replacement]]
                        (when (not= old replacement) ["-change" old replacement]))
                      image-links)
              (mapcat #(vector "-delete_rpath" %) (distinct (:rpaths metadata))))]
    (when (seq args)
      (apply command! "/usr/bin/install_name_tool" (concat args [file])))
    ;; The tool deletes one occurrence per architecture. Shared universal
    ;; layouts have the same duplicate count, so repeat only for actual extras.
    (when (not= (count (:rpaths metadata)) (count (distinct (:rpaths metadata))))
      (loop [remaining (:rpaths (image-info file))]
        (when (seq remaining)
          (apply command! "/usr/bin/install_name_tool"
                 (concat (mapcat #(vector "-delete_rpath" %) (distinct remaining)) [file]))
        (let [after (:rpaths (image-info file))]
          (when (= remaining after)
            (fail (str "Could not remove duplicate runpaths: " file) {:rpaths after}))
          (when (seq after) (recur after))))))))

(defn- preflight-images! [directory images links info]
  (let [image-links (group-by (comp first key) links)]
    (into {}
          (map-indexed
           (fn [index [source target]]
             (let [staged (str (fs/path directory (str index)))]
               (try
                 (copy! source staged)
                 (rewrite-image! staged target (info source) (get image-links target))
                 [target staged]
                 (catch Exception e
                   (throw (ex-info (str "Mach-O rewrite preflight failed for " source ": " (ex-message e))
                                   {:image source :target target} e))))))
           (sort-by val images)))))

(defn audit!
  "Fail if any bundled load command depends on an external non-system path.
  All ordinary dependency links are expected to use @loader_path after bundling."
  [app]
  (let [app (real app)
        images (vec (distinct (map real (filter #(and (not (str/ends-with? (str %) ".o"))
                                                    (mach-o? %)) (audited-app-files app)))))
        metadata (image-infos images)]
    (doseq [file images
            :let [source (real file) metadata (get metadata source)]]
      (when-not (inside? app source)
        (fail (str "Mach-O symlink escapes app: " file) {:resolved source}))
      (when (seq (:rpaths metadata))
        (fail (str "Unexpected runpaths after bundling: " file) {:rpaths (:rpaths metadata)}))
      (doseq [link (:deps metadata)]
        (when-not (and (fs/absolute? link) (system? link))
          (when-not (str/starts-with? link "@loader_path/")
            (fail (str "Nonportable dependency " link " in " file) {:image source :dependency link}))
          (let [resolved (resolve-link link source source [])]
            (when-not (inside? app resolved)
              (fail (str "Dependency escapes app: " link " in " file) {:resolved resolved}))))))
    {:images (count images)}))

(defn bundle!
  "Bundle all external Mach-O dependencies plus GCC runtime/linker support.
  toolchain contains :gcc and :libgccjit installation prefixes. Dry runs never mutate."
  [opts app toolchain]
  (if (:dry-run opts)
    (do
      (println "Bundle recursive Mach-O dependencies for all executables, helpers and ELN files in" (str app))
      (println "Copy external dylibs to" (str (fs/path app "Contents/Frameworks")))
      (println "Copy GCC .a/.o support and relative runtime aliases to" (str (fs/path app "Contents/Resources/gcc/lib"))
               "from" (pr-str toolchain))
      (println "Rewrite install names to @loader_path, remove external/duplicate rpaths, audit all links")
      {:dry-run true})
    (let [{:keys [images links support gcc-root info]} (build-plan app toolchain)
          destinations (atom {})
          copied-support (atom {})
          staging (fs/create-temp-dir {:prefix "emacs-bundle-preflight-"})]
      (try
        ;; Exercise every actual rewrite on disposable copies before touching
        ;; the app, then install those exact verified outputs.
        (let [prepared (preflight-images! staging images links info)]
          (doseq [[target staged] (sort-by key prepared)]
            (fs/create-dirs (fs/parent target))
            (fs/copy staged target {:copy-attributes true :replace-existing true})))
        (doseq [{:keys [source relative runtime?]} support
                :let [target (str (fs/path gcc-root relative))]]
          (when-let [previous (get @destinations target)]
            (when-not (= previous source)
              (fail (str "GCC support library collision at " target) {:sources [previous source]})))
          (when-not (contains? @destinations target)
            (swap! destinations assoc target source)
            (if runtime?
              (let [runtime (get images source)]
                (fs/create-dirs (fs/parent target))
                (when (fs/exists? target) (fs/delete target))
                (fs/create-sym-link target (fs/relativize (fs/parent target) runtime)))
              (when-not (fs/exists? target)
                (if-let [existing (get @copied-support source)]
                  (do
                    (fs/create-dirs (fs/parent target))
                    (fs/create-sym-link target (fs/relativize (fs/parent target) existing)))
                  (do (copy! source target)
                      (swap! copied-support assoc source target)))))))
        (let [audit (audit! app)]
          (println "Bundled and audited" (:images audit) "Mach-O files")
          (assoc audit :libraries (count (filter (fn [[source target]] (not= source target)) images))
                 :gcc-support (count support)))
        (finally (fs/delete-tree staging))))))
