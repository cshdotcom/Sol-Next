import fs from "node:fs/promises";
import path from "node:path";

const storageAliases = ["/sdcard", "/storage/emulated/0"];

async function readableDirectory(name: string): Promise<string> {
  const real = await fs.realpath(name);
  if (!(await fs.stat(real)).isDirectory()) throw Error("所选路径不是文件夹");
  await fs.access(real, fs.constants.R_OK | fs.constants.X_OK);
  return real;
}

export async function mobileDirectory(
  requested: string | null,
  sharedPaths = storageAliases,
) {
  const workspace = await readableDirectory(process.env.CODEX_WEB_WORKSPACE!);
  let shared: string | null = null;
  // Probe Android shared storage live so granting MANAGE_EXTERNAL_STORAGE works immediately
  // without waiting for a restart or relying on a stale boot-time env snapshot.
  for (const alias of sharedPaths) {
    try {
      const candidate = await readableDirectory(alias);
      const handle = await fs.opendir(candidate);
      await handle.close();
      shared = candidate;
      break;
    } catch { /* Try the next Android alias or fall back gracefully. */ }
  }

  const device = path.parse(workspace).root || "/";
  const roots = { workspace, shared, device };
  if (requested == null) return { resolvedPath: workspace, rootPath: device, roots };
  if (!path.isAbsolute(requested)) throw Error("请选择完整的文件夹路径");
  const resolvedPath = await readableDirectory(requested);
  const rootPath = path.parse(resolvedPath).root || "/";
  return { resolvedPath, rootPath, roots };
}
