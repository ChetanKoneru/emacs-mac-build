(ns emacs-mac-build.build-env
  "Environment policy shared by build, bundling and packaging subprocesses."
  (:require [clojure.string :as str]))

(def implicit-toolchain-variables
  #{"CPATH" "C_INCLUDE_PATH" "CPLUS_INCLUDE_PATH" "OBJC_INCLUDE_PATH"
    "GCC_EXEC_PREFIX" "COMPILER_PATH" "LIBRARY_PATH" "LD_LIBRARY_PATH" "LD_RUN_PATH"
    "PKG_CONFIG_PATH" "PKG_CONFIG_LIBDIR" "PKG_CONFIG_SYSROOT_DIR"
    "PKG_CONFIG_SYSTEM_INCLUDE_PATH" "PKG_CONFIG_SYSTEM_LIBRARY_PATH"})

(defn command-environment
  ([overrides] (command-environment (System/getenv) overrides))
  ([inherited overrides]
   (merge (into {} (remove (fn [[key _]]
                            (or (contains? implicit-toolchain-variables key)
                                (str/starts-with? key "DYLD_")))
                          inherited))
          overrides)))
