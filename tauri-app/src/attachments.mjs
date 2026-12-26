import { $ } from "./dom.mjs";

const formats = [
  ["image", "图片", "查看图片", ["jpg", "jpeg", "png", "gif", "webp", "bmp"]],
  ["video", "视频", "播放视频", ["mp4", "m4v", "webm", "mov", "3gp"]],
  ["text", "文本文件", "查看文本", ["txt", "md", "log", "csv", "json", "xml", "yaml", "yml", "ini", "toml", "html", "css", "js"]],
];
const INLINE_IMAGE_LIMIT = 32 * 1024 * 1024;
const fallback = ["file", "文件", ""];
const source = (item) => window.__TAURI__.core.convertFileSrc(item.preview_id, "attachment");

export function createAttachmentCard(body, item, preview) {
  const name = item.file_name || item.content;
  const ext = name.match(/\.([^.\\/]+)$/)?.[1].toLowerCase();
  const [kind, label, action] = formats.find((format) => format[3].includes(ext)) || fallback;
  body.className = "attachment-card attachment-" + kind;
  const badge = document.createElement("span");
  badge.className = "attachment-type";
  badge.textContent = label;
  const percent = document.createElement("span");
  badge.append(percent);
  const filename = document.createElement("strong");
  filename.textContent = name;
  body.append(badge, filename);
  const progress = document.createElement("progress");
  progress.max = 100;
  progress.setAttribute("aria-label", (item.mine ? "发送 " : "接收 ") + name);
  const resume = document.createElement("button");
  resume.type = "button";
  resume.className = "secondary mini";
  resume.textContent = "续传";
  let ready = false;
  function update() {
    if (item.percent === undefined) {
      progress.remove();
      percent.textContent = "";
    } else {
      if (!progress.parentNode) body.append(progress);
      if (item.percent === null) progress.removeAttribute("value");
      else progress.value = item.percent;
      percent.textContent = item.percent === null ? "" : item.percent + "%";
    }
    if (item.resume) {
      resume.onclick = item.resume;
      if (!resume.parentNode) body.append(resume);
    } else resume.remove();
    if (!item.preview_id || ready || !action) return;
    ready = true;
    const button = document.createElement("button");
    button.type = "button";
    button.className = "secondary mini";
    button.textContent = action;
    button.onclick = () => preview(item, kind);
    if (kind === "image" && item.total_size <= INLINE_IMAGE_LIMIT) {
      const image = document.createElement("img");
      image.loading = "lazy";
      image.alt = "";
      image.onerror = () => image.remove();
      image.src = source(item);
      button.prepend(image);
    }
    body.append(button);
  }
  return { update };
}

// Feed large images into the browser's Blob store one block at a time. Each
// native protocol response stays small, including when closing mid-preview.
async function readLargeImage(url, size, signal) {
  let offset = 0;
  const stream = new ReadableStream({
    async pull(controller) {
      const end = Math.min(size, offset + 1024 * 1024) - 1;
      const part = await fetch(url, { headers: { Range: "bytes=" + offset + "-" + end }, signal });
      if (part.status !== 206) throw new Error("无法读取图片");
      const bytes = new Uint8Array(await part.arrayBuffer());
      if (bytes.length !== end - offset + 1) throw new Error("图片大小已改变");
      offset += bytes.length;
      controller.enqueue(bytes);
      if (offset === size) controller.close();
    },
  });
  return new Response(stream).blob();
}

export function setupPreview(save) {
  const dialog = $("attachment-preview");
  const body = $("preview-body");
  const more = $("more-preview");
  let controller = null;
  let objectUrl = null;
  $("close-preview").onclick = () => dialog.close();
  dialog.addEventListener("close", () => {
    controller?.abort();
    if (objectUrl) { URL.revokeObjectURL(objectUrl); objectUrl = null; }
    const video = body.querySelector("video");
    if (video) { video.pause(); video.removeAttribute("src"); video.load(); }
    body.replaceChildren();
    more.onclick = $("save-preview").onclick = null;
  });
  return async (item, kind) => {
    controller = new AbortController();
    const signal = controller.signal;
    const url = source(item);
    $("preview-title").textContent = item.file_name || item.content;
    $("save-preview").onclick = () => save(item);
    more.hidden = true;
    const failed = () => {
      if (signal.aborted) return;
      body.textContent = "无法预览。文件可能已移动、缓存已清理，或当前设备无法解码此格式。";
      more.hidden = true;
    };
    body.replaceChildren();
    dialog.showModal();
    if (kind !== "text") {
      const media = document.createElement(kind === "image" ? "img" : "video");
      if (kind === "image") media.alt = item.file_name || item.content;
      else { media.controls = true; media.autoplay = true; media.playsInline = true; }
      media.onerror = failed;
      if (kind === "image" && item.total_size > INLINE_IMAGE_LIMIT) {
        body.textContent = "正在读取图片…";
        try {
          const blob = await readLargeImage(url, item.total_size, signal);
          if (signal.aborted) return;
          objectUrl = URL.createObjectURL(blob);
          media.src = objectUrl;
        } catch { failed(); return; }
      } else {
        media.src = url;
      }
      body.replaceChildren(media);
      return;
    }
    const pre = document.createElement("pre");
    body.append(pre);
    if (!item.total_size) { pre.textContent = "空文本文件"; return; }
    let offset = 0;
    let decoder;
    const next = async () => {
      more.disabled = true;
      try {
        const end = Math.min(item.total_size, offset + 64 * 1024) - 1;
        const response = await fetch(url, { headers: { Range: "bytes=" + offset + "-" + end }, signal });
        if (response.status !== 206) throw new Error();
        const bytes = new Uint8Array(await response.arrayBuffer());
        if (signal.aborted) return;
        if (bytes.length !== end - offset + 1) throw new Error();
        decoder ??= new TextDecoder(bytes[0] === 255 && bytes[1] === 254 ? "utf-16le" :
          bytes[0] === 254 && bytes[1] === 255 ? "utf-16be" : "utf-8");
        offset += bytes.length;
        pre.textContent = decoder.decode(bytes, { stream: offset < item.total_size });
        pre.scrollTop = 0;
        more.hidden = offset >= item.total_size;
      } catch { failed(); }
      finally { if (!signal.aborted) more.disabled = false; }
    };
    more.onclick = next;
    void next();
  };
}
