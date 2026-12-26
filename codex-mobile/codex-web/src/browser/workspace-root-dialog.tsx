import {
  QueryClient,
  QueryClientProvider,
  keepPreviousData,
  useQuery,
} from "@tanstack/react-query";
import React, { FormEvent, useEffect, useMemo, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { CloseIcon, FolderIcon, UpIcon } from "./icons";

export type WorkspaceDirectoryEntry = {
  name: string;
  path: string;
  type: "directory" | "file";
};

export type WorkspaceDirectoryEntries = {
  directoryPath: string;
  parentPath: string | null;
  entries: WorkspaceDirectoryEntry[];
  roots?: { workspace: string; shared: string | null; device?: string };
};

const TITLE_ID = "codex-web-workspace-root-dialog-title";
const DESCRIPTION_ID = "codex-web-workspace-root-dialog-description";

function errorMessage(error: unknown): string {
  if (error instanceof Error) {
    return error.message;
  }
  return String(error);
}

function WorkspaceRootDialog({
  listDirectory,
  mode = "add",
  initialDirectory = null,
  revealedPath = null,
  onClose,
}: WorkspaceRootDialogOptions & {
  onClose: (value: string | null) => void;
}): React.ReactElement {
  const browsing = mode === "browse";
  const [directoryPath, setDirectoryPath] = useState<string | null>(initialDirectory);
  const [userSelectedPath, setUserSelectedPath] = useState<string | null>(revealedPath);
  const dialogRef = useRef<HTMLDivElement | null>(null);
  const selectedRef = useRef<HTMLButtonElement | null>(null);

  const directoryQuery = useQuery({
    placeholderData: keepPreviousData,
    queryFn: () => listDirectory(directoryPath),
    queryKey: ["workspace-directory-entries", directoryPath],
    retry: false,
  });
  const entries = useMemo(
    () =>
      directoryQuery.data?.entries.filter(
        (entry) => browsing || entry.type === "directory",
      ) ?? [],
    [directoryQuery.data?.entries, browsing],
  );
  const selectedFile = browsing
    ? entries.find(entry => entry.type === "file" && entry.path === userSelectedPath)
    : null;
  useEffect(() => {
    if (browsing && revealedPath && revealedPath === userSelectedPath)
      selectedRef.current?.scrollIntoView({ block: "center" });
  }, [browsing, revealedPath, userSelectedPath, entries]);
  const parentPath = directoryQuery.data?.parentPath ?? null;
  const isBusy = directoryQuery.isFetching;
  const isLoading = directoryQuery.isPending && !directoryQuery.data;
  const queryError = directoryQuery.isError
    ? errorMessage(directoryQuery.error)
    : null;

  function navigateTo(nextDirectoryPath: string): void {
    setUserSelectedPath(browsing ? null : nextDirectoryPath);
    setDirectoryPath(nextDirectoryPath);
  }

  useEffect(() => {
    const host = dialogRef.current?.parentElement;
    function handleFocusOut(event: FocusEvent): void {
      if (
        event.relatedTarget instanceof Node &&
        host?.contains(event.relatedTarget)
      ) {
        // Let focus leave the underlying modal without its focus trap pulling it back.
        event.stopPropagation();
      }
    }
    document.addEventListener("focusout", handleFocusOut, true);
    dialogRef.current?.focus();
    return () => document.removeEventListener("focusout", handleFocusOut, true);
  }, []);

  useEffect(() => {
    function handleKeyDown(event: KeyboardEvent): void {
      if (event.key === "Escape") {
        event.preventDefault();
        event.stopPropagation();
        onClose(null);
      }
    }

    // Handle Escape before the underlying modal's document capture listener.
    window.addEventListener("keydown", handleKeyDown, true);
    return () => window.removeEventListener("keydown", handleKeyDown, true);
  }, [onClose]);

  const mobile = !!sessionStorage.getItem("codex.mobile");
  const tr = (cn: string, en: string) => {
    if (!mobile) return en;
    const fn = (window as unknown as { __codexMobileI18n?: { t?: (k: string, l?: string) => string } }).__codexMobileI18n?.t;
    if (typeof fn === "function") return fn(cn, document.documentElement.lang);
    return /^zh(?:[-_]|$)/i.test(document.documentElement.lang || "zh") ? cn : en;
  };
  const roots = directoryQuery.data?.roots;
  const selectedPath = mobile
    ? directoryQuery.data?.directoryPath
    : userSelectedPath ?? directoryQuery.data?.directoryPath;

  function handleSubmit(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault();
    if (browsing) return;
    if (selectedPath && !isBusy && !queryError) {
      onClose(selectedPath);
    }
  }

  const selectedPathValue = selectedPath ?? "";

  return (
    <>
      <div
        aria-hidden="true"
        className={[
          "extension:bg-token-editor-background/80",
          "electron:bg-[#00000022]",
          "codex-dialog-overlay",
          "fixed",
          "inset-0",
        ].join(" ")}
        data-state="open"
        onClick={() => onClose(null)}
        style={{ pointerEvents: "auto", zIndex: 0 }}
      />
      <div
        aria-describedby={DESCRIPTION_ID}
        aria-labelledby={TITLE_ID}
        aria-modal="true"
        className={[
          "codex-dialog",
          "left-1/2",
          "top-1/2",
          "-translate-x-1/2",
          "-translate-y-1/2",
          "outline-none",
          "fixed",
          "bg-token-dropdown-background/90",
          "text-token-foreground",
          "ring-token-border",
          "max-w-[92vw]",
          "rounded-3xl",
          "ring-[0.5px]",
          "ring-token-border",
          "shadow-lg",
          "backdrop-blur-xl",
          "w-[520px]",
        ].join(" ")}
        data-state="open"
        ref={dialogRef}
        role="dialog"
        style={{ pointerEvents: "auto", zIndex: 1, maxHeight: "92dvh", overflowY: "auto" }}
        tabIndex={-1}
      >
        <form
          className={["flex", "flex-col", "gap-0"].join(" ")}
          onSubmit={handleSubmit}
        >
          <div
            className={[
              "flex",
              "flex-col",
              "gap-0",
              "px-5",
              "py-5",
              "text-base",
              "leading-normal",
              "tracking-normal",
            ].join(" ")}
          >
            <div
              className={[
                "flex",
                "w-full",
                "flex-col",
                "pt-3",
                "first:pt-0",
              ].join(" ")}
            >
              <div
                className={["flex", "flex-col", "items-start", "gap-3"].join(
                  " ",
                )}
              >
                <div
                  className={[
                    "flex",
                    "min-w-0",
                    "flex-1",
                    "flex-col",
                    "gap-1",
                    "self-stretch",
                  ].join(" ")}
                >
                  <div
                    className={[
                      "heading-dialog",
                      "min-w-0",
                      "font-semibold",
                    ].join(" ")}
                    id={TITLE_ID}
                  >
                    {browsing ? tr("浏览文件", "Browse files") :
                      mode === "pick" ? tr("选择文件夹", "Select folder") :
                      mobile ? tr("添加项目", "Add project") : "Add remote project"}
                  </div>
                  <div className={["sr-only"].join(" ")} id={DESCRIPTION_ID}>
                    {browsing ? tr("选择文件后可导出副本。", "Select a file to export a copy.") :
                      tr("选择有权访问的文件夹作为工作目录。", "Choose an accessible folder for your project.")}
                  </div>
                </div>
              </div>
            </div>

            <div
              className={[
                "flex",
                "w-full",
                "flex-col",
                "pt-3",
                "first:pt-0",
                "gap-2",
              ].join(" ")}
            >
              {mobile && <>
                <div className="flex flex-wrap items-center gap-2">
                  <button type="button" className="px-3 py-2 rounded-lg bg-token-input-background"
                    disabled={isBusy} onClick={() => { setDirectoryPath(null); setUserSelectedPath(null); }}>
                    {tr("手机工作区", "Workspace")}</button>
                  <button type="button" className="px-3 py-2 rounded-lg bg-token-input-background disabled:opacity-40"
                    disabled={isBusy || !roots?.shared}
                    onClick={() => { if (roots?.shared) navigateTo(roots.shared); }}>{tr("共享存储", "Shared storage")}</button>
                  <button type="button" className="px-3 py-2 rounded-lg bg-token-input-background"
                    disabled={isBusy}
                    onClick={() => navigateTo(roots?.device || "/")}>{tr("设备根目录 (/)", "Device root (/)")}</button>
                </div>
                {roots && !roots.shared &&
                  <div className="text-sm text-token-description-foreground" role="status">
                    {tr("共享存储暂不可用，请在系统设置中检查文件访问权限。",
                      "Shared storage is unavailable. Check file access in system settings.")}
                  </div>}
              </>}
              <div className={["flex", "flex-col", "gap-0.5"].join(" ")}>
                <span
                  className={["font-medium", "text-token-text-primary"].join(
                    " ",
                  )}
                >
                  {browsing ? tr("选择文件后可导出副本", "Select a file to export a copy") :
                    tr("点按文件夹进入，确认后使用当前目录", "Select folder")}
                </span>
                <div
                  className={[
                    "flex",
                    "h-70",
                    "min-h-56",
                    "flex-col",
                    "gap-3",
                  ].join(" ")}
                >
                  <div
                    className={[
                      "flex",
                      "min-h-0",
                      "min-w-0",
                      "flex-1",
                      "flex-col",
                    ].join(" ")}
                  >
                    <div
                      className={[
                        "mt-1",
                        "mb-2",
                        "flex",
                        "min-w-0",
                        "items-center",
                        "gap-1",
                      ].join(" ")}
                    >
                      <button
                        aria-label={tr("上一级目录", "Enclosing folder")}
                        className={[
                          "border-token-border",
                          "user-select-none",
                          "no-drag",
                          "cursor-interaction",
                          "flex",
                          "items-center",
                          "gap-1",
                          "border",
                          "whitespace-nowrap",
                          "focus:outline-none",
                          "disabled:cursor-not-allowed",
                          "disabled:opacity-40",
                          "rounded-full",
                          "text-token-description-foreground",
                          "enabled:hover:bg-token-list-hover-background",
                          "data-[state=open]:bg-token-list-hover-background",
                          "border-transparent",
                          "h-token-button-composer-sm",
                          "px-1.5",
                          "py-0",
                          "text-sm",
                          "leading-[18px]",
                          "aspect-square",
                          "items-center",
                          "justify-center",
                          "!px-0",
                          "shrink-0",
                        ].join(" ")}
                        disabled={!parentPath || isBusy}
                        onClick={() => {
                          if (parentPath) {
                            navigateTo(parentPath);
                          }
                        }}
                        type="button"
                      >
                        <UpIcon />
                      </button>
                      <input
                        aria-label={tr("当前目录", "Selected folder path")}
                        className={[
                          "w-full",
                          "min-w-0",
                          "flex-1",
                          "rounded-md",
                          "border",
                          "border-token-input-border",
                          "bg-token-input-background",
                          "px-2.5",
                          "py-1.5",
                          "text-sm",
                          "text-token-input-foreground",
                          "outline-none",
                          "disabled:bg-token-foreground/5",
                          "disabled:text-token-text-secondary",
                          "disabled:opacity-100",
                        ].join(" ")}
                        disabled
                        readOnly
                        spellCheck={false}
                        title={selectedPathValue}
                        value={selectedPathValue}
                      />
                    </div>

                    <div
                      className={[
                        "min-h-0",
                        "flex-1",
                        "bg-token-input-background",
                        "border-token-input-border",
                        "flex",
                        "overflow-y-auto",
                        "rounded-lg",
                        "border",
                      ].join(" ")}
                    >
                      <div
                        className={["flex", "w-full", "flex-col", "py-1"].join(
                          " ",
                        )}
                      >
                        {isLoading ? (
                          <div
                            className={[
                              "px-3",
                              "py-2",
                              "text-sm",
                              "text-token-description-foreground",
                            ].join(" ")}
                          >
                            {tr("正在读取…", "Loading...")}
                          </div>
                        ) : queryError ? (
                          <div
                            className={[
                              "px-3",
                              "py-2",
                              "text-sm",
                              "text-token-text-error",
                            ].join(" ")}
                          >
                            {mobile
                              ? tr("此目录不可用，请返回手机工作区，或检查系统文件访问权限。",
                                "Folder unavailable. Return to the workspace or check storage permissions.")
                              : queryError}
                          </div>
                        ) : entries.length === 0 ? (
                          <div
                            className={[
                              "px-3",
                              "py-2",
                              "text-sm",
                              "text-token-description-foreground",
                            ].join(" ")}
                          >
                            {browsing ? tr("文件夹为空", "Empty folder") : tr("没有子文件夹", "No folders")}
                          </div>
                        ) : (
                          entries.map((entry) => {
                            const selected = entry.path === (browsing ? userSelectedPath : selectedPath);
                            return (
                              <button
                                className={[
                                  "flex",
                                  "w-full",
                                  "min-w-0",
                                  "self-stretch",
                                  "items-center",
                                  "gap-2",
                                  "px-3",
                                  "py-1.5",
                                  "text-left",
                                  "text-sm",
                                  "hover:bg-token-foreground/5",
                                  selected
                                    ? "bg-token-list-hover-background"
                                    : "",
                                ]
                                  .filter(Boolean)
                                  .join(" ")}
                                data-path={entry.path}
                                ref={selected ? selectedRef : undefined}
                                aria-pressed={browsing ? selected : undefined}
                                style={selected && browsing ? { outline: "2px solid currentColor", outlineOffset: "-2px" } : undefined}
                                key={entry.path}
                                disabled={mobile && isBusy}
                                onClick={() => {
                                  if (mobile && entry.type === "directory") navigateTo(entry.path);
                                  else setUserSelectedPath(entry.path);
                                }}
                                onDoubleClick={() => {
                                  if (!mobile) navigateTo(entry.path);
                                }}
                                title={entry.path}
                                type="button"
                              >
                                {entry.type === "directory" ? <FolderIcon /> :
                                  <svg aria-hidden="true" width="20" height="20" viewBox="0 0 20 20"
                                    fill="none" stroke="currentColor" className="icon-xs shrink-0">
                                    <path d="M4 2h8l4 4v12H4zM11 2v5h5M7 10h6M7 13h5" />
                                  </svg>}
                                <span className={["truncate"].join(" ")}>
                                  {entry.name}
                                </span>
                              </button>
                            );
                          })
                        )}
                      </div>
                    </div>
                  </div>
                </div>
              </div>
            </div>

            <div
              className={[
                "flex",
                "w-full",
                "flex-col",
                "pt-3",
                "first:pt-0",
              ].join(" ")}
            >
              <div
                className={[
                  "flex",
                  "w-full",
                  "items-center",
                  "justify-end",
                  "gap-3",
                ].join(" ")}
              >
                <button
                  className={[
                    "border-token-border",
                    "user-select-none",
                    "no-drag",
                    "cursor-interaction",
                    "flex",
                    "items-center",
                    "gap-1",
                    "border",
                    "whitespace-nowrap",
                    "focus:outline-none",
                    "disabled:cursor-not-allowed",
                    "disabled:opacity-40",
                    "rounded-lg",
                    "text-token-description-foreground",
                    "enabled:hover:bg-token-list-hover-background",
                    "data-[state=open]:bg-token-list-hover-background",
                    "border-transparent",
                    "px-4",
                    "py-1.5",
                    "text-base",
                    "leading-[18px]",
                  ].join(" ")}
                  onClick={() => onClose(null)}
                  type="button"
                >
                  {tr("取消", "Cancel")}
                </button>
                <button
                  className={[
                    "border-token-border",
                    "user-select-none",
                    "no-drag",
                    "cursor-interaction",
                    "flex",
                    "items-center",
                    "gap-1",
                    "border",
                    "whitespace-nowrap",
                    "focus:outline-none",
                    "disabled:cursor-not-allowed",
                    "disabled:opacity-40",
                    "rounded-lg",
                    "bg-token-foreground",
                    "enabled:hover:bg-token-foreground/80",
                    "data-[state=open]:bg-token-foreground/80",
                    "text-token-dropdown-background",
                    "px-4",
                    "py-1.5",
                    "text-base",
                    "leading-[18px]",
                  ].join(" ")}
                  disabled={!(browsing ? selectedFile : selectedPath) || isBusy || !!queryError}
                  type={browsing ? "button" : "submit"}
                  onClick={browsing ? event => {
                    if (event.isTrusted && selectedFile && !isBusy && !queryError) onClose(selectedFile.path);
                  } : undefined}
                >
                  {browsing ? tr("导出文件", "Export file") :
                    mode === "pick" ? tr("选择此目录", "Select folder") :
                    tr("添加项目", "Add project")}
                </button>
              </div>
            </div>
          </div>
        </form>

        <button
          aria-label={tr("关闭", "Close")}
          className={[
            "no-drag",
            "absolute",
            "top-4",
            "right-4",
            "cursor-interaction",
            "rounded",
            "p-1",
            "leading-none",
            "text-token-foreground/80",
            "hover:bg-token-toolbar-hover-background",
            "focus:ring-1",
            "focus:ring-token-focus-border",
            "focus:outline-none",
          ].join(" ")}
          onClick={() => onClose(null)}
          type="button"
        >
          <CloseIcon />
        </button>
      </div>
    </>
  );
}

function ensureHost(): HTMLElement {
  const DIALOG_ID = "codex-web-workspace-root-dialog";
  let element = document.getElementById(DIALOG_ID);
  if (!element) {
    element = document.createElement("div");
    element.id = DIALOG_ID;
    Object.assign(element.style, {
      inset: "0",
      isolation: "isolate",
      pointerEvents: "none",
      position: "fixed",
      zIndex: "var(--max-app-overlay-z-index, 10000)",
    });
    // The project form stays open underneath. Keep its modal focus and scroll
    // handlers from intercepting interactions with this separate React root.
    for (const eventName of [
      "click",
      "focusin",
      "mousedown",
      "pointerdown",
      "touchmove",
      "wheel",
    ] as const) {
      element.addEventListener(eventName, (event) => event.stopPropagation());
    }
    document.body.append(element);
  }
  return element;
}

type WorkspaceRootDialogOptions = {
  mode?: "add" | "pick" | "browse";
  initialDirectory?: string | null;
  revealedPath?: string | null;
  listDirectory: (
    directoryPath: string | null,
  ) => Promise<WorkspaceDirectoryEntries>;
};

export async function openSelectWorkspaceRootDialog({
  listDirectory,
  mode,
  initialDirectory,
  revealedPath,
}: WorkspaceRootDialogOptions): Promise<string | null> {
  const host = ensureHost();
  if (host.dataset.busy) return null;
  host.dataset.busy = "true";
  const activeElement = document.activeElement;

  const queryClient = new QueryClient({
    defaultOptions: {
      queries: {
        retry: false,
      },
    },
  });

  const { resolveFn, promise } = ((): {
    promise: Promise<string | null>;
    resolveFn: (target: string | null) => void;
  } => {
    let resolveFn = null;
    const promise = new Promise<string | null>((resolve) => {
      resolveFn = resolve;
    });

    return {
      resolveFn: resolveFn as any,
      promise,
    };
  })();

  const reactRoot = createRoot(host);
  reactRoot.render(
    <QueryClientProvider client={queryClient}>
      <WorkspaceRootDialog
        listDirectory={listDirectory}
        mode={mode}
        initialDirectory={initialDirectory}
        revealedPath={revealedPath}
        onClose={resolveFn}
      />
    </QueryClientProvider>,
  );

  const result = await promise;

  reactRoot.unmount();
  delete host.dataset.busy;
  queryClient.clear();

  if (activeElement instanceof HTMLElement) {
    activeElement.focus();
  }

  return result;
}
