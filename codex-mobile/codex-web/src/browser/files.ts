import { emitRendererEvent, isRecord } from "./shim";

type CodexFetchMessage = {
  body?: string;
  headers?: Record<string, string>;
  hostId?: string;
  method: string;
  requestId: string;
  type: "fetch";
  url: string;
};

type PickFilesRequest = {
  imagesOnly?: boolean;
  pickerTitle?: string;
  acceptedFileExtensions?: string[];
  allowMultiple?: boolean;
  kind?: string;
};

type UploadedFile = { label: string; path: string; fsPath: string };
const uploadedPaths = new WeakMap<File, string>();
export const getUploadedFilePath = (file: File): string | null => uploadedPaths.get(file) ?? null;

function openBrowserFilePicker({
  allowMultiple,
  imagesOnly,
  acceptedFileExtensions,
  kind,
}: {
  allowMultiple: boolean;
  imagesOnly?: boolean;
  acceptedFileExtensions?: string[];
  kind?: string;
}): Promise<File[]> {
  return new Promise((resolve, reject) => {
    const input = document.createElement("input");
    let settled = false;

    function cleanup(): void {
      input.removeEventListener("cancel", handleCancel);
      input.removeEventListener("change", handleChange);
      input.remove();
    }

    function finish(files: File[]): void {
      if (settled) {
        return;
      }
      settled = true;
      cleanup();
      resolve(files);
    }

    function fail(error: unknown): void {
      if (settled) {
        return;
      }
      settled = true;
      cleanup();
      reject(error);
    }

    function handleCancel(): void {
      finish([]);
    }

    function handleChange(): void {
      finish(Array.from(input.files ?? []));
    }

    input.type = "file";
    input.multiple = allowMultiple;
    if (imagesOnly) {
      input.accept = "image/*";
    } else if (acceptedFileExtensions?.length) {
      input.accept = acceptedFileExtensions.map(extension => extension.startsWith(".") ? extension : "." + extension).join(",");
    }
    if (kind === "directory") input.webkitdirectory = true;
    Object.assign(input.style, {
      height: "1px",
      left: "-9999px",
      opacity: "0",
      position: "fixed",
      top: "0",
      width: "1px",
    });
    input.addEventListener("cancel", handleCancel);
    input.addEventListener("change", handleChange);
    document.body.append(input);

    try {
      input.click();
    } catch (error) {
      fail(error);
    }
  });
}

let activeUploads = 0;
export async function uploadFiles(files: File[]): Promise<UploadedFile[]> {
  if (!files.length) return [];
  if (++activeUploads === 1) document.documentElement.setAttribute("data-solnext-uploading", "");
  try {
    if (files.length > 20) throw new Error("一次最多添加 20 个文件，请重新选择");
    if (files.reduce((sum,file)=>sum + file.size,0) >= 100*1024*1024)
      throw new Error("所选文件合计过大，请分批上传，每批小于 100 MB");
    return await persistFiles(files);
  } catch (error) {
    const message=error instanceof Error && /^(一次最多|所选文件|存储空间)/.test(error.message)
      ? error.message : "文件未能添加，请检查文件后重试";
    window.dispatchEvent(new CustomEvent("solnext-file-transfer-error",{detail:message}));
    throw error;
  } finally {
    // Allow the composer to mount its own attachment pills before re-enabling dispatch.
    requestAnimationFrame(() => requestAnimationFrame(() => {
      if (--activeUploads === 0) document.documentElement.removeAttribute("data-solnext-uploading");
    }));
  }
}

async function persistFiles(files: File[]): Promise<UploadedFile[]> {

  const uploadUrl = new URL("/__backend/upload", window.location.href);
  const formData = new FormData();

  for (const file of files) {
    formData.append("files", file, file.name || "upload");
  }

  const response = await fetch(uploadUrl, {
    method: "POST",
    body: formData,
  });

  if (!response.ok) {
    if (response.status===413) throw new Error("所选文件合计过大，请分批上传，每批小于 100 MB");
    if (response.status===507) throw new Error("存储空间不足，无法添加文件");
    throw new Error(`Upload failed: ${response.status} ${response.statusText}`);
  }

  const uploaded: UploadedFile[] = (await response.json()).files;
  if (!Array.isArray(uploaded) || uploaded.length !== files.length || uploaded.some(file => !file.path?.startsWith("/"))) {
    throw new Error("The server did not persist all selected files.");
  }
  files.forEach((file, index) => uploadedPaths.set(file, uploaded[index].path));
  return uploaded;
}

// Keep the native attachment service contract and UI; only replace desktop I/O.
export function adaptNativeFileServices<T extends object>(services: T): T {
  const original = Reflect.get(services, "fileAttachments");
  const attachments = new Proxy(original ?? {}, {
    get(target, key) {
      if (key === "pickFiles") return async (options: PickFilesRequest = {}) => {
        const files = await openBrowserFilePicker({ ...options, allowMultiple: options.allowMultiple !== false });
        return uploadFiles(files);
      };
      if (key === "persistImageFileToTemp") return async ({ bytes, mimeType }: { bytes: Uint8Array; mimeType: string }) => {
        const extension = ({ "image/png": "png", "image/jpeg": "jpg", "image/webp": "webp", "image/gif": "gif" } as Record<string, string>)[mimeType];
        if (!extension) return null;
        const buffer = Uint8Array.from(bytes).buffer;
        const [file] = await uploadFiles([new File([buffer], `clipboard-${crypto.randomUUID()}.${extension}`, { type: mimeType })]);
        return file.path;
      };
      return Reflect.get(target, key);
    },
  });
  async function download(href: string, name: string) {
    if (sessionStorage.getItem("codex.mobile")) {
      if (href.startsWith("blob:")) {
        const blob = await (await fetch(href)).blob();
        const [file] = await uploadFiles([new File([blob], name)]);
        href = "/__backend/download?path=" + encodeURIComponent(file.path);
      }
      window.location.href = href + "&name=" + encodeURIComponent(name);
      return;
    }
    const anchor = document.createElement("a");
    anchor.href = href;
    anchor.download = name;
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
  }
  async function saveCopy(options: { bytes?: Uint8Array; path?: string; fileName?: string }) {
    const name = options.fileName ?? options.path?.split("/").at(-1) ?? "download";
    if (options.bytes != null) {
      const blob = new Blob([Uint8Array.from(options.bytes).buffer]);
      const url = URL.createObjectURL(blob);
      await download(url, name);
      setTimeout(() => URL.revokeObjectURL(url), 60000);
    } else {
      if (!options.path?.startsWith("/")) throw new Error("File is outside the current workspace.");
      const url = "/__backend/download?path=" + encodeURIComponent(options.path);
      const response = await fetch(url, { method: "HEAD" });
      if (!response.ok) throw new Error("File download failed: " + response.status);
      await download(url, name);
    }
    return { path: name };
  }
  const workspaceFiles = new Proxy(Reflect.get(services, "workspaceFiles") ?? {}, {
    get(target, key) {
      if (key === "saveCopy" || key === "downloadCopy") return saveCopy;
      if (key === "saveStream") return async ({ fileName, source }: { fileName: string; source: { readChunk(): Promise<Uint8Array | null> } }) => {
        const chunks: ArrayBuffer[] = [];
        for (;;) { const chunk = await source.readChunk(); if (chunk == null) break; chunks.push(Uint8Array.from(chunk).buffer); }
        const url = URL.createObjectURL(new Blob(chunks));
        await download(url, fileName);
        setTimeout(() => URL.revokeObjectURL(url), 60000);
        return { path: fileName };
      };
      return Reflect.get(target, key);
    },
  });
  return new Proxy(services, { get(target, key) {
    if (key === "fileAttachments") return attachments;
    if (key === "workspaceFiles") return workspaceFiles;
    return Reflect.get(target, key);
  } });
}

export function installNativeFileTransfer(): void {
  const replayed = new WeakSet<Event>();
  for (const type of ["drop", "paste"]) document.addEventListener(type, async event => {
    if (replayed.has(event)) return;
    const transfer = event instanceof DragEvent ? event.dataTransfer : event instanceof ClipboardEvent ? event.clipboardData : null;
    const files = Array.from(transfer?.files ?? []);
    if (!files.length || !event.target || files.every(file => uploadedPaths.has(file))) return;
    const target = event.target;
    event.preventDefault();
    event.stopImmediatePropagation();
    try {
      await uploadFiles(files);
      if (target instanceof Node && !target.isConnected) return;
      const data = new DataTransfer();
      files.forEach(file => data.items.add(file));
      for (const mime of transfer?.types ?? []) if (mime !== "Files") data.setData(mime, transfer!.getData(mime));
      const copy = type === "drop"
        ? new DragEvent(type, { bubbles: true, cancelable: true, dataTransfer: data, clientX: (event as DragEvent).clientX, clientY: (event as DragEvent).clientY })
        : new ClipboardEvent(type, { bubbles: true, cancelable: true, clipboardData: data });
      replayed.add(copy);
      target.dispatchEvent(copy);
    } catch (error) {
      console.error("File transfer failed", error);
    }
  }, true);
}

export async function handleLocalFilePickerMessage(message: CodexFetchMessage) {
  try {
    const response = await handleLocalFilePickerMessageInner(message);

    sendFetchResponse(message, {
      responseType: "success",
      body: response,
    });
  } catch (error) {
    console.error(error);

    sendFetchResponse(message, {
      responseType: "error",
      status: 432,
      error: errorMessage(error),
    });
  }
}

async function handleLocalFilePickerMessageInner(message: CodexFetchMessage) {
  const request = parsePickFilesRequest(message);
  const allowMultiple = message.url === "vscode://codex/pick-files";

  const selectedFiles = await openBrowserFilePicker({
    allowMultiple,
    imagesOnly: request.imagesOnly,
  });

  const uploadedFiles = await uploadFiles(selectedFiles);

  return allowMultiple
    ? { files: uploadedFiles }
    : { file: uploadedFiles[0] ?? null };
}

function isCodexFetchMessage(value: unknown): value is CodexFetchMessage {
  return isRecord(value) && value.type === "fetch";
}

export function isLocalFilePickerMessage(
  value: unknown,
): value is CodexFetchMessage {
  return (
    isCodexFetchMessage(value) &&
    value.method.toUpperCase() === "POST" &&
    (value.url === "vscode://codex/pick-files" ||
      value.url === "vscode://codex/pick-file")
  );
}

function parsePickFilesRequest(message: CodexFetchMessage): PickFilesRequest {
  if (!message.body) {
    return {};
  }

  try {
    const parsed = JSON.parse(message.body) as unknown;
    if (!isRecord(parsed)) {
      return {};
    }
    return {
      imagesOnly:
        typeof parsed.imagesOnly === "boolean" ? parsed.imagesOnly : undefined,
      pickerTitle:
        typeof parsed.pickerTitle === "string" ? parsed.pickerTitle : undefined,
    };
  } catch {
    return {};
  }
}

function sendFetchResponse(
  message: CodexFetchMessage,
  response:
    | {
        responseType: "success";
        body: unknown;
        status?: number;
      }
    | {
        responseType: "error";
        error: string;
        status?: number;
      },
): void {
  const payload =
    response.responseType === "success"
      ? {
          type: "fetch-response",
          responseType: "success",
          requestId: message.requestId,
          status: response.status ?? 200,
          headers: { "content-type": "application/json" },
          bodyJsonString: JSON.stringify(response.body),
        }
      : {
          type: "fetch-response",
          responseType: "error",
          requestId: message.requestId,
          status: response.status ?? 432,
          error: response.error,
        };

  emitRendererEvent("codex_desktop:message-for-view", [payload]);
}

function errorMessage(error: unknown): string {
  if (error instanceof Error) {
    return error.message;
  }
  return String(error);
}
