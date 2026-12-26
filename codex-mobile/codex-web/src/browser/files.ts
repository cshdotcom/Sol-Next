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

const mobileByteLimit = 100 * 1024 * 1024;
const fileLabel = (cn: string, en: string) => {
  const tr = (window as unknown as { __codexMobileI18n?: { t?: (k: string, l?: string) => string } }).__codexMobileI18n?.t;
  if (typeof tr === "function") return tr(cn, document.documentElement.lang);
  return /^zh(?:[-_]|$)/i.test(document.documentElement.lang || "zh") ? cn : en;
};
class FileTransferError extends Error {}
function notifyTransferError(message: string) {
  window.dispatchEvent(new CustomEvent("solnext-file-transfer-error", { detail: message }));
}
function checkExportSize(size: number) {
  if (size < mobileByteLimit) return;
  const message = fileLabel("导出文件需小于 100 MiB。请缩小文件后重试。", "Exported files must be under 100 MiB. Reduce the file size and try again.");
  notifyTransferError(message);
  throw new FileTransferError(message);
}
let activeUploads = 0;
export async function uploadFiles(files: File[]): Promise<UploadedFile[]> {
  if (!files.length) return [];
  if (++activeUploads === 1) document.documentElement.setAttribute("data-solnext-uploading", "");
  try {
    if (files.length > 20) throw new FileTransferError(fileLabel("一次最多添加 20 个文件，请重新选择", "Select at most 20 files at a time."));
    const total = files.reduce((sum, file) => sum + file.size, 0);
    if (sessionStorage.getItem("codex.mobile")) {
      if (total > mobileBatchSize) throw mobileBatchError();
    } else if (total >= mobileByteLimit)
      throw new FileTransferError(fileLabel("所选文件合计过大，请分批上传，每批小于 100 MiB", "Select files totaling less than 100 MiB per batch."));
    return await persistFiles(files);
  } catch (error) {
    const message = error instanceof FileTransferError
      ? error.message : fileLabel("文件未能添加，请检查文件后重试", "Could not add the files. Check the files and try again.");
    notifyTransferError(message);
    throw error;
  } finally {
    // Allow the composer to mount its own attachment pills before re-enabling dispatch.
    requestAnimationFrame(() => requestAnimationFrame(() => {
      if (--activeUploads === 0) document.documentElement.removeAttribute("data-solnext-uploading");
    }));
  }
}

const mobileChunkSize = 2 * 1024 * 1024;
const mobileBatchSize = 2 * 1024 * 1024 * 1024;
const mobileBatchError = () => new FileTransferError(fileLabel(
  "所选文件合计不能超过 2 GiB，请分批上传", "Select at most 2 GiB of files per batch.",
));

// Limit actual HTTP requests across simultaneous pickers, pastes and exports.
// Leave browser connection slots available for messages and file previews.
let availableUploads = 3;
const uploadQueue: Array<() => void> = [];
async function uploadRequest(url: URL, options: RequestInit) {
  if (availableUploads) availableUploads--;
  else await new Promise<void>(resolve => uploadQueue.push(resolve));
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 30_000);
  try {
    const response = await fetch(url, {...options, signal: controller.signal});
    if (response.status === 413) throw mobileBatchError();
    if (response.status === 507) throw new FileTransferError(fileLabel(
      "存储空间不足，请释放空间后重试", "Insufficient storage. Free some space and try again.",
    ));
    if (response.status === 408 || response.status === 429 || response.status >= 500) {
      throw new Error("Retry upload: " + response.status);
    }
    if (response.status === 409 && options.method === "PUT") return await response.json();
    if (!response.ok) throw new FileTransferError(fileLabel(
      "上传已中断，请重新选择文件", "Upload interrupted. Select the files again.",
    ));
    return response.status === 204 ? null : await response.json();
  } finally {
    clearTimeout(timeout);
    const next = uploadQueue.shift();
    if (next) next();
    else availableUploads++;
  }
}

async function retryUpload<T>(operation: (attempt: number) => Promise<T>): Promise<T> {
  for (let attempt = 0; ; attempt++) {
    try { return await operation(attempt); }
    catch (cause) {
      if (cause instanceof FileTransferError || attempt === 5) throw cause;
      await new Promise(resolve => setTimeout(resolve, 125 * (2 ** attempt)));
    }
  }
}

async function uploadMobile(files: File[]): Promise<UploadedFile[]> {
  const url = new URL("/__backend/uploads/" + crypto.randomUUID(), window.location.href);
  const body = JSON.stringify(files.map(file => ({label: file.name || "upload", size: file.size})));
  let stopped = false;
  try {
    const state = await retryUpload(() => uploadRequest(url, {method: "POST", body}));
    if (state.files) return state.files;
    await Promise.all(files.map(async (file, index) => {
      let offset = state.offsets[index];
      while (offset < file.size && !stopped) {
        const end = Math.min(file.size, offset + mobileChunkSize);
        const chunk = new URL(url.href);
        chunk.search = "?file=" + index + "&offset=" + offset;
        await retryUpload(async attempt => {
          if (stopped) return;
          if (attempt) {
            // A dropped reply doesn't mean a dropped write.
            const current = (await uploadRequest(url, {method: "GET"})).offsets[index];
            if (current === end) return;
            if (current !== offset) throw new Error("Unexpected upload offset");
          }
          if (stopped) return;
          const ack = await uploadRequest(chunk, {method: "PUT", body: file.slice(offset, end)});
          if (ack.offset !== end) throw new Error("Unexpected upload acknowledgement");
        });
        offset = end;
      }
    }));
    const finish = new URL(url.href);
    finish.search = "?finish=1";
    return (await retryUpload(() => uploadRequest(finish, {method: "POST"}))).files;
  } catch (cause) {
    stopped = true;
    void uploadRequest(url, {method: "DELETE"}).catch(() => {});
    throw cause;
  }
}

async function persistFiles(files: File[], exporting = false): Promise<UploadedFile[]> {
  const uploaded = sessionStorage.getItem("codex.mobile")
    ? await uploadMobile(files)
    : await uploadDesktop(files, exporting);
  if (!Array.isArray(uploaded) || uploaded.length !== files.length || uploaded.some(file => !file.path?.startsWith("/"))) {
    throw new Error("The server did not persist all selected files.");
  }
  files.forEach((file, index) => uploadedPaths.set(file, uploaded[index]!.path));
  return uploaded;
}

async function uploadDesktop(files: File[], exporting: boolean): Promise<UploadedFile[]> {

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
    if (response.status === 413) throw new FileTransferError(exporting
      ? fileLabel("导出文件过大，请缩小文件后重试", "Export too large. Reduce the file size and try again.")
      : fileLabel("所选文件合计过大，请分批上传，每批小于 100 MiB", "Select files totaling less than 100 MiB per batch."));
    if (response.status === 507) throw new FileTransferError(fileLabel("存储空间不足，请释放空间后重试", "Insufficient storage. Free some space and try again."));
    throw new Error(`Upload failed: ${response.status} ${response.statusText}`);
  }

  return (await response.json()).files;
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
        return file!.path;
      };
      return Reflect.get(target, key);
    },
  });
  function download(href: string, name: string) {
    if (sessionStorage.getItem("codex.mobile")) {
      window.location.href = href + "&name=" + encodeURIComponent(name);
      return;
    }
    const anchor = document.createElement("a");
    anchor.href = href;
    anchor.download = name;
    document.body.append(anchor);
    try { anchor.click(); } finally { anchor.remove(); }
  }
  async function downloadBytes(parts: BlobPart[], name: string) {
    if (sessionStorage.getItem("codex.mobile")) {
      // Hand the File to the native transfer endpoint directly. Round-tripping
      // through a blob URL would keep a second copy alive after a failed export.
      try {
        const [file] = await persistFiles([new File(parts, name)], true);
        download("/__backend/download?path=" + encodeURIComponent(file!.path), name);
      } catch (error) {
        notifyTransferError(error instanceof FileTransferError ? error.message :
          fileLabel("导出失败，请检查连接后重试", "Export failed. Check your connection and try again."));
        throw error;
      }
      return;
    }
    const url = URL.createObjectURL(new Blob(parts));
    let clicked = false;
    try {
      download(url, name);
      clicked = true;
    } finally {
      // Browsers can consume a download asynchronously after the click.
      if (clicked) setTimeout(() => URL.revokeObjectURL(url), 60000);
      else URL.revokeObjectURL(url);
    }
  }
  async function saveCopy(options: { bytes?: Uint8Array; path?: string; fileName?: string }) {
    const name = options.fileName ?? options.path?.split("/").at(-1) ?? "download";
    if (options.bytes != null) {
      if (sessionStorage.getItem("codex.mobile")) checkExportSize(options.bytes.byteLength);
      await downloadBytes([Uint8Array.from(options.bytes).buffer], name);
    } else {
      if (!options.path?.startsWith("/")) throw new Error("File is outside the current workspace.");
      const url = "/__backend/download?path=" + encodeURIComponent(options.path);
      const response = await fetch(url, { method: "HEAD" });
      if (!response.ok) throw new Error("File download failed: " + response.status);
      download(url, name);
    }
    return { path: name };
  }
  const workspaceFiles = new Proxy(Reflect.get(services, "workspaceFiles") ?? {}, {
    get(target, key) {
      if (key === "saveCopy" || key === "downloadCopy") return saveCopy;
      if (key === "saveStream") return async ({ fileName, source }: { fileName: string; source: { readChunk(): Promise<Uint8Array | null> } }) => {
        const chunks: ArrayBuffer[] = [];
        const mobile = !!sessionStorage.getItem("codex.mobile");
        let bytes = 0;
        for (;;) {
          const chunk = await source.readChunk();
          if (chunk == null) break;
          bytes += chunk.byteLength;
          if (mobile) checkExportSize(bytes);
          // Sources may reuse the transfer buffer for the next read.
          if (chunk.byteLength) chunks.push(Uint8Array.from(chunk).buffer);
        }
        await downloadBytes(chunks, fileName);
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
