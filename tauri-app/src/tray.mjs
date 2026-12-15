import { paintAvatar } from "./avatars.mjs";
import { $ } from "./dom.mjs";
import { cleanNickname } from "./ui-model.mjs";

function summary(item) {
  const content = item.kind === "file" ? "[文件] " + (item.file_name || "").split(/[\\/]/).pop() : item.content;
  return String(content || "").slice(0, 160).replace(/\s+/g, " ").trim();
}

function unreadRows(state) {
  const rows = [];
  for (const group of state.savedGroups) {
    const chat = state.conversations.get(group.group_id);
    if (!chat) continue;
    const groupName = group.group_name || "群聊";
    for (const [key, entry] of chat.unread) {
      const direct = key !== "group";
      const sender = entry.nickname || String(entry.from || "未知设备").slice(0, 8);
      rows.push({
        groupId: group.group_id, deviceId: direct ? key : null,
        title: direct ? sender : groupName,
        context: direct ? groupName : "",
        avatar: (direct ? entry.avatar : group.settings?.avatar) || null,
        summary: direct ? entry.summary : sender + "：" + entry.summary,
        count: entry.count, order: entry.order,
      });
    }
  }
  return rows.sort((a, b) => b.order - a.order);
}

export function renderRows(list, rows, open) {
  const nodes = rows.map(row => {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "unread-row";
    const avatar = document.createElement("span");
    avatar.className = "unread-avatar" + (row.deviceId ? " person" : "");
    avatar.setAttribute("aria-hidden", "true");
    paintAvatar(avatar, row.title, row.avatar);
    if (avatar.firstChild?.tagName === "IMG") {
      avatar.firstChild.onerror = () => paintAvatar(avatar, row.title, null);
    }
    const text = document.createElement("span");
    text.className = "unread-text";
    const heading = document.createElement("span");
    const title = document.createElement("strong");
    title.textContent = row.title;
    const context = document.createElement("small");
    context.textContent = row.context;
    heading.append(title, context);
    const detail = document.createElement("span");
    detail.textContent = row.summary;
    text.append(heading, detail);
    const count = document.createElement("span");
    count.className = "unread-count";
    count.textContent = row.count > 99 ? "99+" : row.count;
    count.setAttribute("aria-label", row.count + " 条未读");
    button.append(avatar, text, count);
    button.onclick = () => open(row);
    return button;
  });
  list.replaceChildren(...nodes);
}

// WebView2 already decodes the chat thumbnails and can draw Chinese initials.
async function trayIcon(row) {
  const canvas = document.createElement("canvas");
  canvas.width = canvas.height = 32;
  const ctx = canvas.getContext("2d");
  const photo = new Image();
  if (row.avatar) {
    photo.src = "data:image/png;base64," + row.avatar;
    try { await photo.decode(); } catch { /* Fall back to the initial. */ }
  }
  ctx.beginPath();
  ctx.roundRect(0, 0, 32, 32, row.deviceId ? 16 : 8);
  ctx.clip();
  ctx.fillStyle = row.deviceId ? "#117567" : "#2457ad";
  ctx.fillRect(0, 0, 32, 32);
  if (photo.naturalWidth) ctx.drawImage(photo, 0, 0, 32, 32);
  else {
    ctx.fillStyle = "#fff";
    ctx.font = 'bold 23px "Microsoft YaHei UI", sans-serif';
    ctx.textAlign = "center";
    ctx.textBaseline = "middle";
    ctx.fillText(Array.from(row.title.trim())[0] || "#", 16, 17);
  }
  return Array.from(ctx.getImageData(0, 0, 32, 32).data);
}

export function setupTray({ state, call, listen, openNotificationTarget, recordIssue }) {
  let order = 0, ignored = 0;
  let pending = false, sending = false, lastRows;
  const dialog = $("unread-dialog");
  $("close-unread").onclick = () => dialog.close();

  function showList(rows) {
    renderRows($("unread-list"), rows, async row => {
      await openNotificationTarget(row);
      dialog.close();
    });
  }

  // Keep a single update in flight. A newer message or read can supersede a
  // thumbnail still being decoded, even while the main window is hidden.
  async function sync() {
    pending = true;
    if (sending) return;
    sending = true;
    try {
      while (pending) {
        pending = false;
        const all = unreadRows(state);
        if (dialog.open) {
          if (all.length) showList(all);
          else dialog.close();
        }
        const rows = state.settings.trayPreview ? all.filter(row => row.order > ignored) : [];
        if (lastRows && rows.length === lastRows.length &&
            rows.every((row, i) => Object.keys(row).every(key => row[key] === lastRows[i][key]))) continue;
        const icon = rows.length ? await trayIcon(rows[0]) : [];
        if (pending) continue;
        await call("set_tray_unread", { rows, icon });
        lastRows = rows;
      }
    } catch (err) {
      recordIssue("更新托盘提醒失败", err);
    } finally {
      sending = false;
      if (pending) void sync();
    }
  }

  function membersChanged(groupId, members) {
    const unread = state.conversations.get(groupId)?.unread;
    if (!unread?.size) return;
    let changed = false;
    for (const member of members) {
      const entry = unread.get(member.device_id);
      if (!entry) continue;
      const nickname = cleanNickname(member.nickname) || entry.nickname;
      if (entry.avatar !== member.avatar || entry.nickname !== nickname) {
        entry.avatar = member.avatar;
        entry.nickname = nickname;
        changed = true;
      }
    }
    if (changed) void sync();
  }

  async function refreshSender(groupId, deviceId) {
    if (!state.conversations.get(groupId)?.unread.has(deviceId)) return;
    try { membersChanged(groupId, await call("get_members", { groupId })); }
    catch { /* A disconnected group still has its local message history. */ }
  }

  function receive(chat, key, item) {
    const previous = chat.unread.get(key);
    const member = chat.groupId === state.session?.group_id &&
      state.members.find(m => m.device_id === item.from);
    chat.unread.set(key, {
      from: item.from, summary: summary(item), order: ++order,
      count: (previous?.count || 0) + 1, nickname: state.nicknames.get(item.from) ||
        (previous?.from === item.from ? previous?.nickname : ""),
      avatar: key === "group" ? null : member ? member.avatar : previous?.avatar,
    });
    void sync();
    if (key !== "group" && !member && !previous) void refreshSender(chat.groupId, key);
  }

  listen?.("mesh://tray-action", async ({ payload }) => {
    if (payload.type === "ignore") {
      ignored = Math.max(ignored, payload.order);
      void sync();
    } else if (payload.type === "all") {
      const rows = unreadRows(state);
      if (rows.length) {
        showList(rows);
        dialog.showModal();
      }
      await call("open_main_window");
    } else if (payload.type === "open") {
      if (dialog.open) dialog.close();
      await openNotificationTarget(payload);
    }
  });
  return { receive, sync, membersChanged, refreshSender };
}
