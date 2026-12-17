;;; macos-startup.el --- Startup for self-contained macOS bundles -*- lexical-binding: t; -*-

;;; Commentary:
;; Loaded by loadup.el so these hooks also run with -Q, before user startup.
;; before-init-hook covers ports where the post-dump hook runs before the
;; invocation directory is ready, or is not called by the runtime.
;; Paths are resolved at runtime, allowing the application to be relocated.

;;; Code:

(defun macos-startup--in-app-bundle-p ()
  "Return non-nil when Emacs was invoked from a macOS app bundle."
  (and (eq system-type 'darwin)
       invocation-directory
       (string-match-p "\\.app/Contents/MacOS/?\\'" invocation-directory)))

(defun macos-startup--gcc-library-directories (resources)
  "Find bundled GCC library directories beneath RESOURCES."
  (let ((root (expand-file-name "gcc/lib" resources)))
    (when (file-directory-p root)
      (delete-dups
       (cons root
             (mapcar #'file-name-directory
                     (directory-files-recursively
                      root "\\(?:libgcc\\|libemutls[^/]*\\)\\.a\\'")))))))

(defun macos-startup--sdk-library-directory (paths)
  "Find the selected SDK library directory if PATHS lack libSystem.
Older systems can supply libSystem in /usr/lib without a developer SDK."
  (unless (catch 'found
            (dolist (dir (cons "/usr/lib" paths))
              (when (or (file-exists-p (expand-file-name "libSystem.tbd" dir))
                        (file-exists-p (expand-file-name "libSystem.dylib" dir)))
                (throw 'found t))))
    (when (file-executable-p "/usr/bin/xcrun")
      (with-temp-buffer
        (when (zerop (call-process "/usr/bin/xcrun" nil (list t nil) nil
                                  "--sdk" "macosx" "--show-sdk-path"))
          (let ((dir (expand-file-name
                      "usr/lib"
                      (replace-regexp-in-string "[\r\n]+\\'" "" (buffer-string)))))
            (when (file-directory-p dir) dir)))))))

(defun macos-startup--init ()
  "Set source and native compiler paths for this app invocation."
  (when (macos-startup--in-app-bundle-p)
    (let* ((resources (expand-file-name "../Resources/" invocation-directory))
           (sources (expand-file-name "src" resources)))
      ;; find-function-C-source appends "src" to source-directory.
      (when (file-directory-p sources)
        (setq source-directory resources))
      (when (and (fboundp 'native-comp-available-p) (native-comp-available-p))
        (let* ((bundled (macos-startup--gcc-library-directories resources))
               (existing (split-string (or (getenv "LIBRARY_PATH") "") ":" t))
               (sdk (macos-startup--sdk-library-directory (append bundled existing)))
               (paths (delete-dups (append bundled (and sdk (list sdk)) existing))))
          (when paths
            (setenv "LIBRARY_PATH" (mapconcat #'identity paths ":"))))))))

(add-hook 'after-pdump-load-hook #'macos-startup--init)
(add-hook 'before-init-hook #'macos-startup--init)

(provide 'macos-startup)
;;; macos-startup.el ends here
