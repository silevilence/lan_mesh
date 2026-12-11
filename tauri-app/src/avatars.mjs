export function paintAvatar(node, name, image) {
  if (image) {
    const src = "data:image/png;base64," + image;
    let img = node.firstElementChild;
    if (img?.tagName !== "IMG") {
      img = document.createElement("img");
      img.alt = "";
      node.replaceChildren(img);
    }
    if (img.getAttribute("src") !== src) img.src = src;
  } else {
    const initial = Array.from(name || "#")[0];
    if (node.textContent !== initial || node.firstElementChild) node.textContent = initial;
  }
}

async function thumbnail(file) {
  const photo = await createImageBitmap(file);
  try {
    const side = Math.min(photo.width, photo.height);
    const canvas = document.createElement("canvas");
    canvas.width = canvas.height = 96;
    canvas.getContext("2d").drawImage(photo, (photo.width - side) / 2, (photo.height - side) / 2,
      side, side, 0, 0, 96, 96);
    return canvas.toDataURL("image/png").split(",")[1];
  } finally { photo.close(); }
}

export function avatarEditor(container, reportError) {
  const preview = container.querySelector(".avatar-preview");
  const input = container.querySelector("input");
  let current = null, name = "", generation = 0, dirty = false;
  function show(image) {
    current = image;
    paintAvatar(preview, name, image);
  }
  input.onchange = async () => {
    const file = input.files[0];
    if (!file) return;
    const ticket = ++generation;
    try {
      const image = await thumbnail(file);
      if (ticket === generation) { show(image); dirty = true; }
    } catch (err) { reportError("读取头像失败", err); }
    finally { input.value = ""; }
  };
  container.querySelector("button").onclick = () => { generation++; show(null); dirty = true; };
  return {
    reset(image, label) { generation++; name = label; dirty = false; show(image); },
    get image() { return current; }, get dirty() { return dirty; },
  };
}
