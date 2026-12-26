const text = (value) => String(value ?? "");
const short = (value) => text(value).slice(0, 8);

export function cleanNickname(value) {
  return text(value).trim().slice(0, 24);
}

export function rememberNickname(nicknames, deviceId, nickname) {
  const clean = cleanNickname(nickname);
  if (!deviceId || !clean) return false;
  const changed = nicknames.get(deviceId) !== clean;
  nicknames.set(deviceId, clean);
  return changed;
}

export function displayName(deviceId, { sessionDeviceId, settingsNickname, nicknames }) {
  if (!deviceId) return "未知设备";
  const nickname = deviceId === sessionDeviceId
    ? cleanNickname(settingsNickname) || nicknames.get(deviceId)
    : nicknames.get(deviceId);
  return nickname ? `${nickname}(${short(deviceId)})` : short(deviceId);
}

export function visibleMembers(members, conversations = new Map(), unread = new Set()) {
  const onlineNicknames = new Set(
    members
      .filter((member) => member.online)
      .map((member) => cleanNickname(member.nickname))
      .filter(Boolean),
  );
  return members.filter((member) => {
    const nickname = cleanNickname(member.nickname);
    return conversations.has(member.device_id) || unread.has(member.device_id) ||
      member.online || !nickname || !onlineNicknames.has(nickname);
  });
}

export function syncMemberNicknames(nicknames, members) {
  for (const member of members) {
    const nickname = cleanNickname(member.nickname);
    if (nickname) nicknames.set(member.device_id, nickname);
  }
}

export function routeLabel(member, routes, neighbors = []) {
  if (!member.online) return "离线";
  if (neighbors.some((n) => n.device_id === member.device_id)) return "直接连接";
  const route = routes.find((r) => r.target_device_id === member.device_id);
  const next = route && neighbors.find((n) => n.neighbor_id === route.next_hop);
  return next?.device_id ? "经中继连接" : "路径待确认";
}

export function groupExitLabel(group) {
  if (group.role === "relay" && group.status !== "unreachable") return "停止本机中继";
  if (group.role === "leaf" && group.status !== "unreachable") return "退出群组";
  return "从本机移除群组";
}

export function formatBytes(value) {
  if (value < 1024) return `${value} B`;
  if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`;
  return `${(value / 1024 / 1024).toFixed(1)} MB`;
}

export function missingChunks(item) {
  const indices = Array.from({ length: item.chunk_count || 0 }, (_, index) => index);
  return item.chunks ? indices.filter(index => !item.chunks.has(index)) : indices.slice(item.done_chunks || 0);
}

export function transferredBytes(item) {
  if (!item.chunk_count) return 0;
  return Math.min(item.total_size, Math.ceil(item.total_size / item.chunk_count) * (item.done_chunks || 0));
}

export function transferSpeed(item) {
  const seconds = ((item.updatedAt || Date.now()) - item.firstSeen) / 1000;
  return seconds > 0 ? transferredBytes(item) / seconds : 0;
}

export function canResume(item) {
  return ["failed", "interrupted", "waiting"].includes(item.status) && item.done_chunks < item.chunk_count;
}

export function transferStatus(item) {
  switch (item.status) {
    case "preparing": return "准备发送";
    case "failed":
      if (item.direction === "outgoing" && !item.chunk_count) return "发送失败";
      return item.error?.startsWith("hash mismatch:") ? "校验失败" : "传输中断";
    case "interrupted": return "上次传输的连接已断开";
    case "requesting": return "正在请求续传";
    case "waiting": return "已请求续传，等待分片";
    case "done": return item.exported ? "已另存" : "已完成";
    default: return "";
  }
}

export function fileMessageState(item) {
  const sending = item.direction === "outgoing";
  if (item.status === "done") {
    const received = item.exported ? "已另存" : "已接收 · 如需保留，请在退出前另存（缓存最多保留 7 天）";
    return {
      status: sending ? "已发送" : received, percent: undefined,
      path: item.path, preview_id: item.preview_id, total_size: item.total_size,
    };
  }
  const status = transferStatus(item) || (sending ? "发送中" : "接收中");
  // No total yet. Show an indeterminate bar only while preparing the file.
  if (!item.chunk_count) return { status, percent: item.status === "preparing" ? null : undefined };
  const percent = Math.min(99, Math.floor(100 * item.done_chunks / item.chunk_count));
  return { status, percent };
}

export function conversationPresentation(session, selected, nameOf) {
  const isGroup = selected.type === "group";
  return {
    title: isGroup ? session.group_name || "群聊" : `单聊 ${nameOf(selected.id)}`,
    leaveLabel: isGroup
      ? groupExitLabel(session)
      : "返回群聊",
    leaveAction: isGroup ? "close-session" : "open-group",
  };
}

export function encodeShare(value) {
  const bytes = new TextEncoder().encode(JSON.stringify(value));
  return `lanmesh:${btoa(String.fromCharCode(...bytes))}`;
}

export function decodeShare(value) {
  const input = String(value ?? "").trim();
  const line = input.split(/\r?\n/).at(-1).trim();
  const code = line.match(/^(?:分享码\s*[:：]\s*)?lanmesh:([A-Za-z0-9+/=]+)$/i)?.[1] || input;
  const bytes = Uint8Array.from(atob(code), (char) => char.charCodeAt(0));
  return JSON.parse(new TextDecoder().decode(bytes));
}
