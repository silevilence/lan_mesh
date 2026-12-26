import { avatarEditor, paintAvatar } from "./avatars.mjs";
import { createTimeline } from "./chat-timeline.mjs";
import { createSidebar } from "./chat-sidebar.mjs";
import { setupTray } from "./tray.mjs";
import { setupUpdates } from "./update-ui.mjs";
import { $ } from "./dom.mjs";
import { setupGroupForms } from "./group-forms.mjs";
import { confirmAction, showIssue, recordIssue, reportError, setStatus } from "./feedback.mjs";
import {
  canResume,
  cleanNickname,
  conversationPresentation,
  fileMessageState,
  formatBytes,
  groupExitLabel,
  missingChunks,
  displayName as formatDisplayName,
  rememberNickname as cacheNickname,
  routeLabel as formatRouteLabel,
  syncMemberNicknames,
} from "./ui-model.mjs";

const tauri = window.__TAURI__;
const invoke = tauri?.core?.invoke ?? tauri?.invoke;
const listen = tauri?.event?.listen;
const reconnectNotice = "连接暂时中断，草稿已保留，正在后台重连…";

document.querySelectorAll("form,input").forEach((node) => {
  node.autocomplete = "off";
});

const state = {
  session: null,
  selected: null,
  view: "chat",
  settings: loadSettings(),
  nicknames: new Map(),
  members: [],
  savedGroups: [],
  routes: [],
  neighbors: [],
  relays: [],
  networkInterfaces: [],
  groupMessages: [],
  directMessages: new Map(),
  transfers: new Map(),
  conversations: new Map(),
};

const text = (value) => String(value ?? "");
const short = (value) => text(value).slice(0, 8);
const headerOf = (message) => message?.header ?? {};
const payloadOf = (message) => message?.payload ?? {};
const sourceOf = (message) => headerOf(message).source_device_id ?? headerOf(message).sourceDeviceId;
const targetOf = (message) => headerOf(message).target ?? {};
const groupNameOf = (session) => session?.group_name || "群聊";
const nicknameOf = (payload) => payload?.sender_nickname ?? payload?.senderNickname ?? "";

function loadSettings() {
  const defaults = {
    sendKey: "ctrl_enter", nickname: "", closeToTray: true,
    notificationsEnabled: true, trayPreview: true, retainInstaller: true,
  };
  try {
    const saved = JSON.parse(localStorage.getItem("lanMeshSettings") || "{}");
    return { ...defaults, trayPreview: saved.notificationsEnabled ?? true, ...saved };
  } catch (err) {
    recordIssue("读取设置失败，已使用默认设置", err);
    return defaults;
  }
}

async function saveSettings() {
  localStorage.setItem("lanMeshSettings", JSON.stringify(state.settings));
  $("nickname").value = state.settings.nickname;
  $("send-key").value = state.settings.sendKey;
  $("close-to-tray").checked = state.settings.closeToTray;
  $("notifications-enabled").checked = state.settings.notificationsEnabled;
  tray.sync();
  $("retain-installer").checked = state.settings.retainInstaller;
  await syncDesktopSettings();
  renderSendHint();
  renderAll();
}

async function syncDesktopSettings() {
  await Promise.all([
    call("set_close_to_tray", { enabled: state.settings.closeToTray }),
    call("set_notifications_enabled", { enabled: state.settings.notificationsEnabled }),
    call("set_retain_installer", { enabled: state.settings.retainInstaller }),
  ]);
}

const { checkForUpdate, installReceivedUpdate } = setupUpdates({ call, state, formatBytes });
const profileAvatar = avatarEditor($("profile-avatar-editor"), reportError);
function memberAvatar(id) { return state.members.find(member => member.device_id === id)?.avatar || null; }
const timeline = createTimeline({ displayName, memberAvatar, saveReceivedFile, installReceivedUpdate });
const { renderSessionList, renderMembers, renderTransfers, showChat } = createSidebar({
  state, call, displayName, routeLabel, openGroup, openDirect, activateSavedGroup, retrySavedGroup,
  deleteSavedGroup, reviewGroup, openJoinDialog: (relay) => openJoinDialog(relay), showIssue,
  reportError, saveReceivedFile, retryTransfer, markConversationRead,
});
const { openCreateDialog, openJoinDialog, loadNetworkInterfaces } = setupGroupForms({ state, call, setSession, renderSessionList, loadSavedGroups });
const messages = $("messages");
const tray = setupTray({ state, call, listen, openNotificationTarget, recordIssue });
const events = $("events");

const eventLines = [];
const eventNames = {
  "neighbor-online": "设备已连接", "neighbor-offline": "设备已断开",
  "message-received": "收到消息", "member-changed": "成员信息已变更",
  "transfer-progress": "文件传输", "groups-changed": "群组列表已更新",
  "update-progress": "下载应用更新", "update-package-ready": "收到并校验了更新包",
  "notification-opened": "已打开消息通知", "desktop-error": "桌面操作失败",
};
function log(name, payload) {
  const groupId = payload?.group_id || payload?.groupId;
  const groupName = state.savedGroups.find((g) => g.group_id === groupId)?.group_name;
  const action = payload?.operation || eventNames[name.replace("mesh://", "")] || name;
  const progress = { running: "传输中", done: "已完成", failed: "已中断" }[payload?.status];
  const context = [name, groupId, payload?.file_id, payload?.message?.type, payload?.status].filter(Boolean);
  eventLines.push([new Date().toLocaleTimeString(), groupName || (groupId && "群组 " + short(groupId)), action, payload?.file_name, progress].filter(Boolean).join(" · ") + "  (" + context.join(" · ") + ")");
  if (eventLines.length > 100) eventLines.shift();
  if (events.parentElement.open) events.textContent = eventLines.join("\n");
}
events.parentElement.addEventListener("toggle", () => {
  if (events.parentElement.open) events.textContent = eventLines.join("\n");
});

async function call(command, args = {}) {
  if (!invoke) throw new Error("Tauri invoke API is unavailable");
  return invoke(command, args);
}

function showDialog(id) {
  const dialog = $(id);
  if (dialog?.showModal) dialog.showModal();
}

function closeDialog(id) {
  $(id)?.close();
}

function sessionLabel() {
  if (!state.session) return "未连接";
  return state.savedGroups.find(g => g.group_id === state.session.group_id)?.created_here ? "本机创建的群组" : "已加入群组";
}

function rememberNickname(deviceId, nickname) {
  return cacheNickname(state.nicknames, deviceId, nickname);
}

function displayName(deviceId) {
  return formatDisplayName(deviceId, {
    sessionDeviceId: state.session?.device_id,
    settingsNickname: state.settings.nickname,
    nicknames: state.nicknames,
  });
}

function senderNickname() {
  return cleanNickname(state.settings.nickname) || null;
}

function conversationsFor(groupId) {
  if (!state.conversations.has(groupId)) {
    state.conversations.set(groupId, { groupId, groupMessages: [], directMessages: new Map(), transfers: new Map(), drafts: new Map(), unread: new Map() });
  }
  return state.conversations.get(groupId);
}

function saveDraft() {
  if (!state.selected) return;
  const key = state.selected.id || "group";
  const message = $("message-input").value;
  const file = $("file-path").value;
  if (message || file) state.drafts.set(key, { message, file });
  else state.drafts.delete(key);
}

function restoreDraft() {
  if ($("file-dialog").open) closeDialog("file-dialog");
  if ($("group-options").open) closeDialog("group-options");
  const draft = state.drafts?.get(state.selected?.id || "group");
  $("message-input").value = draft?.message || "";
  $("file-path").value = draft?.file || "";
}

let navigationVersion = 0;

function setSession(session, groupName = "", deviceId = null) {
  navigationVersion++;
  session.group_name = groupName || session.group_name || groupNameOf(session);
  saveDraft();
  state.session = session;
  state.selected = deviceId ? { type: "direct", id: deviceId } : { type: "group" };
  state.members = [];
  state.routes = [];
  state.neighbors = [];
  Object.assign(state, conversationsFor(session.group_id));
  restoreDraft();
  showChat();
  rememberNickname(session.device_id, state.settings.nickname);
  setStatus("已打开 " + groupNameOf(session));
  if (session.status !== "unreachable") void announceNickname();
  loadSavedGroups();
  renderAll();
}

function clearSession() {
  navigationVersion++;
  state.session = null;
  state.selected = null;
  state.members = [];
  state.routes = [];
  state.neighbors = [];
  state.groupMessages = [];
  state.directMessages = new Map();
  state.transfers = new Map();
  state.drafts = null;
  state.unread = null;
  restoreDraft();
  showChat();
  setStatus("尚未打开群组");
  renderAll();
}

function updateSessionStatus(status) {
  state.session.status = status;
  if (status === "connected" && $("status").textContent === reconnectNotice) {
    setStatus("");
  }
}

let groupListVersion = 0;
async function loadSavedGroups() {
  const version = ++groupListVersion;
  try {
    const groups = await call("list_saved_groups");
    if (version !== groupListVersion) return;
    for (const group of groups) {
      const old = state.savedGroups.find((item) => item.group_id === group.group_id);
      if (group.last_error && (old?.last_error !== group.last_error || old?.last_error_at_ms !== group.last_error_at_ms)) {
        recordIssue("连接群组失败 · " + group.group_name, group.last_error, { key: "group:" + group.group_id, at: group.last_error_at_ms ?? null });
      }
    }
    state.savedGroups = groups;
    tray.sync();
    const active = groups.find((g) => g.group_id === state.session?.group_id);
    if (active) { Object.assign(state.session, active); updateSessionStatus(active.status); }
    renderSessionList();
    if (active) renderConversation();
  } catch (err) {
    reportError("读取群组列表失败", err);
  }
}

function forgetRelayGroup(groupId) {
  state.relays = state.relays.filter((relay) => relay.group_id !== groupId);
}

function renderAll() {
  renderView();
  markConversationRead();
  renderSessionList();
  renderMembers();
  renderConversation();
  renderTransfers();
}

function renderView() {
  $("chat-view").classList.toggle("hidden", state.view !== "chat");
  $("settings-view").classList.toggle("hidden", state.view !== "settings");
  $("open-chat-view").setAttribute("aria-pressed", String(state.view === "chat"));
  $("open-settings-view").setAttribute("aria-pressed", String(state.view === "settings"));
  $("open-chat-view").classList.toggle("active", state.view === "chat");
  $("open-chat-view").classList.toggle("secondary", state.view !== "chat");
  $("open-settings-view").classList.toggle("active", state.view === "settings");
  $("open-settings-view").classList.toggle("secondary", state.view !== "settings");
}

function renderSendHint() {
  $("send-hint").textContent =
    state.settings.sendKey === "enter"
      ? "Enter 发送，Shift+Enter 或 Ctrl+Enter 换行。"
      : "Ctrl+Enter 发送，Enter 换行。";
  const send = $("send-text").querySelector("button[type=submit]");
  send.title = $("send-hint").textContent;
  send.setAttribute("aria-describedby", "send-hint");
}

function routeLabel(member) {
  return formatRouteLabel(member, state.routes, state.neighbors);
}

function openGroup() {
  if (!state.session) return;
  navigationVersion++;
  saveDraft();
  state.selected = { type: "group" };
  restoreDraft();
  showChat();
  renderAll();
}

function openDirect(deviceId) {
  if (!state.session || !deviceId) return;
  navigationVersion++;
  saveDraft();
  state.selected = { type: "direct", id: deviceId };
  restoreDraft();
  showChat();
  if (!state.directMessages.has(deviceId)) state.directMessages.set(deviceId, []);
  renderAll();
}

function activeMessages() {
  if (state.selected?.type === "group") return state.groupMessages;
  if (state.selected?.type !== "direct") return [];
  if (!state.directMessages.has(state.selected.id)) state.directMessages.set(state.selected.id, []);
  return state.directMessages.get(state.selected.id);
}

function renderConversation() {
  const hasSelection = Boolean(state.session && state.selected);
  $("empty-state").classList.toggle("hidden", hasSelection);
  $("chat-pane").classList.toggle("hidden", !hasSelection);
  $("chat-view").classList.toggle("has-conversation", hasSelection);
  if (!hasSelection) { timeline.show(null); return; }

  const isGroup = state.selected.type === "group";
  const presentation = conversationPresentation(state.session, state.selected, displayName);
  $("peer-title").textContent = presentation.title;
  $("message-input").placeholder = isGroup ? "写消息给群成员…" : "写消息给" + displayName(state.selected.id) + "…";
  const disconnected = state.session.status === "unreachable";
  const subtitle = isGroup ? sessionLabel() : groupNameOf(state.session) + " · 单聊";
  $("peer-subtitle").textContent = disconnected ? "连接中断 · 重连后可发送" : subtitle;
  $("peer-subtitle").title = disconnected ? subtitle + " · 连接中断，草稿保留，重连后可发送" : subtitle;
  $("send-text").querySelector("button[type=submit]").disabled = disconnected;
  $("attach-file").disabled = disconnected;
  $("peer-title").title = presentation.title;
  paintAvatar($("chat-avatar"), isGroup ? presentation.title : displayName(state.selected.id), isGroup ? state.session.settings?.avatar : memberAvatar(state.selected.id));
  $("chat-avatar").classList.toggle("person", !isGroup);
  $("chat-options").hidden = !isGroup;
  $("share-button").classList.toggle("hidden", !isGroup);
  $("back-group").hidden = isGroup;
  timeline.show(activeMessages(), isGroup);
  markConversationRead();
}

function readingChat() {
  return state.selected && state.view === "chat" && !document.hidden && document.hasFocus() &&
    $("chat-pane").getClientRects().length && !document.querySelector("dialog[open]");
}

function markConversationRead() {
  if (!readingChat()) return;
  if (state.unread.delete(state.selected.id || "group")) {
    tray.sync();
    renderSessionList();
    renderMembers();
  }
}

function markUnread(chat, key, item) {
  if (chat.unread === state.unread && (state.selected?.id || "group") === key && readingChat()) return;
  const first = !chat.unread.has(key);
  tray.receive(chat, key, item);
  if (!first) return;
  renderSessionList();
  if (chat.unread === state.unread) renderMembers();
}

document.addEventListener("visibilitychange", markConversationRead);
window.addEventListener("focus", markConversationRead);
document.addEventListener("close", markConversationRead, true);
function pushMessage(list, item, visible = true) {
  item.at ??= Date.now();
  let index = list.length;
  while (index > 0 && list[index - 1].at > item.at) index--;
  list.splice(index, 0, item);
  if (visible) timeline.insert(list, item, index);
}

function addIncoming(message, groupId) {
  if (!message || !groupId) return;
  if (message.type !== "text" && message.type !== "update_package") return;
  const current = groupId === state.session?.group_id;
  const chat = conversationsFor(groupId);
  const self = current ? state.session.device_id : state.savedGroups.find((group) => group.group_id === groupId)?.device_id;
  const source = sourceOf(message);
  const target = targetOf(message);
  const payload = payloadOf(message);
  const learnedNickname = rememberNickname(source, nicknameOf(payload));
  const item = {
    from: source,
    mine: source === self,
    status: "已接收",
    content: message.type === "text" ? payload.content : `更新包 v${payload.version} · ${payload.file_name}`,
    kind: message.type === "update_package" ? "update" : "text",
    file_id: payload.file_id,
    version: payload.version,
    ready: false,
    at: headerOf(message).timestamp_ms || Date.now(),
  };

  if (target.kind === "device" || target.device_id || target.deviceId) {
    const peer = source === self ? target.device_id ?? target.deviceId : source;
    if (!chat.directMessages.has(peer)) chat.directMessages.set(peer, []);
    pushMessage(chat.directMessages.get(peer), item, current);
    if (!item.mine) markUnread(chat, peer, item);
    if (current && learnedNickname) { renderMembers(); renderConversation(); }
    return;
  }
  pushMessage(chat.groupMessages, item, current);
  if (!item.mine) markUnread(chat, "group", item);
  if (current && learnedNickname) { renderMembers(); renderConversation(); }
}

function markUpdatePackageReady(payload) {
  const chat = conversationsFor(payload.group_id);
  const messagesByConversation = [chat.groupMessages, ...chat.directMessages.values()];
  for (const list of messagesByConversation) {
    const item = list.find((message) => message.kind === "update" && message.file_id === payload.file_id);
    if (item) {
      item.ready = payload.installable === true;
      item.status = item.ready ? "文件已校验，可以安装" : `文件已校验，版本不高于当前版本 ${payload.current_version || $("settings-version").textContent}，无需安装`;
      if (payload.group_id === state.session?.group_id) timeline.update(item);
      return;
    }
  }
}

async function refreshMembers() {
  if (!state.session || state.session.status === "unreachable") return;
  const groupId = state.session.group_id;
  try {
    const [memberList, statusSnapshot] = await Promise.all([
      call("get_members", { groupId }),
      call("get_connection_status", { groupId }),
    ]);
    if (state.session?.group_id !== groupId) return;
    syncMemberNicknames(state.nicknames, memberList);
    state.members = memberList.sort((a, b) => text(a.device_id).localeCompare(text(b.device_id)));
    tray.membersChanged(groupId, memberList);
    state.routes = statusSnapshot.routes;
    state.neighbors = statusSnapshot.neighbors || [];
    renderMembers();
    renderConversation();
  } catch (err) {
    if (state.session?.group_id === groupId) reportError("读取群成员失败", err);
  }
}

async function announceNickname() {
  if (!state.session) return;
  try {
    await call("announce_nickname", { groupId: state.session.group_id, nickname: senderNickname() });
  } catch (err) {
    reportError("同步昵称失败", err);
  }
  await refreshMembers();
}

async function activateSavedGroup(group, deviceId = null) {
  const version = ++navigationVersion;
  try {
    const active = await call("activate_saved_group", { groupId: group.group_id });
    if (version !== navigationVersion) return false;
    setSession(active, active.group_name, deviceId);
    return true;
  } catch (err) {
    reportError("打开群组失败", err);
    loadSavedGroups();
  }
}

async function retrySavedGroup(group) {
  const version = ++navigationVersion;
  try {
    const active = await call("retry_saved_group", { groupId: group.group_id });
    if (version !== navigationVersion) return false;
    if (state.session?.group_id === active.group_id) {
      Object.assign(state.session, active, { status: "connected" });
      showChat();
      renderAll();
      void announceNickname();
      void loadSavedGroups();
    } else {
      setSession(active, active.group_name);
    }
    setStatus(`已重新连接 ${active.group_name}`);
    return true;
  } catch (err) {
    reportError("重连失败", err);
    loadSavedGroups();
  }
}

function reviewGroup(group) {
  if (state.session?.group_id === group.group_id) showChat();
  else if (group.status === "unreachable") setSession({ ...group });
  else return activateSavedGroup(group);
}

async function deleteSavedGroup(group) {
  if (group.group_id === state.session?.group_id) saveDraft();
  const chat = state.conversations.get(group.group_id);
  const unsavedFiles = [...(chat?.transfers.values() || [])]
    .filter((f) => f.direction === "incoming" && f.status === "done" && !f.exported).length;
  const action = groupExitLabel(group);
  const notice = [action + "“" + groupNameOf(group) + "”？"];
  if (action === "停止本机中继") notice.push("本机将停止转发。依赖本机的成员可能断线。");
  notice.push("本机将移除群组记录和本次运行的聊天记录。");
  if (chat?.drafts.size) notice.push("还有 " + chat.drafts.size + " 个会话有未发送的草稿。");
  if (unsavedFiles) notice.push("还有 " + unsavedFiles + " 个接收文件未另存，移除后将无法从聊天或传输列表另存。");
  if (chat?.drafts.size || unsavedFiles) notice.push("如需处理，请取消并选择“查看本群聊天和文件”。");
  if (!await confirmAction(action, notice.join("\n\n"), action)) return false;
  try {
    const command = group.group_id === state.session?.group_id ? "close_session" : "delete_saved_group";
    await call(command, { groupId: group.group_id });
    forgetRelayGroup(group.group_id);
    state.conversations.delete(group.group_id);
    tray.sync();
    if (group.group_id === state.session?.group_id) clearSession();
    await loadSavedGroups();
    setStatus("已删除群组记录");
    return true;
  } catch (err) {
    reportError("删除失败", err);
  }
}

function rememberTransfer(payload) {
  const now = Date.now();
  rememberNickname(payload.from, nicknameOf(payload));
  const chat = conversationsFor(payload.group_id);
  const old = chat.transfers.get(payload.file_id) || { firstSeen: now };
  if (old.status === "done") return;
  const chunks = old.chunks || new Set();
  if (payload.status !== "failed") chunks.add(payload.chunk_index);
  if (payload.status === "failed" && payload.error?.startsWith("hash mismatch:")) chunks.clear();
  if (payload.status === "failed" && (old.status !== "failed" || old.error !== payload.error)) {
    old.failedAt = now;
    old.issue = recordIssue("文件传输失败 · " + (payload.file_name || payload.file_id), payload.error, {
      key: "file:" + payload.group_id + ":" + payload.file_id, at: now,
      context: "群组：" + payload.group_id + "\n文件：" + payload.file_id,
    });
  }
  const done_chunks = chunks.size;
  const status = payload.direction === "outgoing" && payload.status !== "failed"
    ? (done_chunks >= payload.chunk_count ? "done" : "running")
    : payload.status;
  Object.assign(old, {
    ...payload,
    chunks,
    done_chunks,
    updatedAt: now,
    status,
  });
  chat.transfers.set(payload.file_id, old);
  if (!old.message && payload.direction === "incoming") addReceivedFile(chat, old);
  else updateFileMessage(old);
  if (payload.group_id === state.session?.group_id) renderTransfers();
}

function updateFileMessage(transfer) {
  const item = transfer.message;
  if (!item) return;
  const next = fileMessageState(transfer);
  // Avoid measuring the chat layout for every 64 KiB chunk.
  if (transfer.status === "running" && item.status === next.status && item.percent === next.percent) return;
  Object.assign(item, next, {
    issue: transfer.status === "failed" ? transfer.issue : null,
    resume: canResume(transfer) ? () => retryTransfer(transfer) : null,
  });
  timeline.update(item);
}

function addReceivedFile(chat, transfer) {
  const { group_id, file_id, file_name, from, target_device_id } = transfer;
  const item = { from, mine: false, kind: "file", group_id, file_id, file_name, content: file_name || file_id };
  transfer.message = item;
  updateFileMessage(transfer);
  const peer = target_device_id ? from : null;
  if (peer && !chat.directMessages.has(peer)) chat.directMessages.set(peer, []);
  pushMessage(peer ? chat.directMessages.get(peer) : chat.groupMessages, item, group_id === state.session?.group_id);
  markUnread(chat, peer || "group", item);
}

async function saveReceivedFile(item) {
  try {
    const saved = await call("save_file_as", { path: item.path, fileName: item.file_name });
    const transfer = !item.mine && state.conversations.get(item.group_id)?.transfers.get(item.file_id);
    if (transfer) {
      transfer.exported = true;
      updateFileMessage(transfer);
    }
    if (item.group_id === state.session?.group_id) renderTransfers();
    setStatus(`已另存为：${saved}`, $("attachment-preview"));
  } catch (err) {
    if (err !== "未选择保存位置") reportError("另存文件失败，缓存可能已清理或文件已移动", err, $("attachment-preview"));
  }
}

function markInterruptedTransfers(groupId, neighborId) {
  const chat = state.conversations.get(groupId);
  if (!chat) return;
  const group = state.savedGroups.find((g) => g.group_id === groupId) || (state.session?.group_id === groupId && state.session);
  for (const item of chat.transfers.values()) {
    if (item.status === "failed" || item.status === "done") continue;
    if (group?.role === "leaf" || (neighborId && item.neighbor_id === neighborId)) {
      item.status = "interrupted";
      updateFileMessage(item);
    }
  }
  if (groupId === state.session?.group_id) renderTransfers();
}

async function retryTransfer(item) {
  if (!canResume(item)) return;
  const missing = missingChunks(item);
  if (!missing.length) return;
  item.status = "requesting";
  item.error = "";
  updateFileMessage(item);
  renderTransfers();
  const { group_id: groupId, file_id: fileId } = item;
  try {
    if (item.direction === "outgoing") {
      await call("resume_file_transfer", { groupId, fileId, missingChunks: missing });
    } else {
      await call("request_file_resume", { groupId, fileId, missingChunks: missing, targetDeviceId: item.from || null });
      if (item.status === "requesting") item.status = "waiting";
    }
  } catch (err) {
    if (item.status === "done") return;
    item.status = "failed";
    item.error = String(err);
    item.failedAt = Date.now();
    item.issue = reportError("文件续传失败", item.error, undefined, { key: "file:" + groupId + ":" + fileId, at: item.failedAt,
      context: "群组：" + groupId + "\n文件：" + item.file_name + " (" + fileId + ")" });
  }
  updateFileMessage(item);
  if (state.session?.group_id === groupId) renderTransfers();
}

async function openNotificationTarget(data = {}) {
  const version = ++navigationVersion;
  if (!state.savedGroups.some((item) => item.group_id === data.groupId)) await loadSavedGroups();
  const group = state.savedGroups.find((item) => item.group_id === data.groupId);
  if (version !== navigationVersion) return;
  if (group) {
    state.view = "chat";
    if (group.group_id !== state.session?.group_id) {
      if (group.status === "unreachable") setSession({ ...group }, group.group_name, data.deviceId);
      else await activateSavedGroup(group, data.deviceId);
    } else if (data.deviceId) openDirect(data.deviceId);
    else openGroup();
  }
  await call("open_main_window");
}

$("welcome-create").onclick = openCreateDialog;
$("welcome-join").onclick = () => openJoinDialog();
$("open-create").addEventListener("click", openCreateDialog);
$("open-join").addEventListener("click", () => openJoinDialog());
$("close-create").addEventListener("click", () => closeDialog("create-dialog"));
$("close-join").addEventListener("click", () => closeDialog("join-dialog"));
$("close-share").addEventListener("click", () => closeDialog("share-dialog"));
$("close-share-update").addEventListener("click", () => closeDialog("share-update-dialog"));
$("back-group").onclick = openGroup;
$("attach-file").onclick = () => {
  const name = state.selected.type === "group" ? groupNameOf(state.session) : displayName(state.selected.id);
  $("file-recipient").textContent = "发送给「" + name + "」";
  showDialog("file-dialog");
};
$("close-file").onclick = () => closeDialog("file-dialog");
$("open-chat-view").addEventListener("click", () => {
  state.view = "chat";
  renderAll();
});
$("open-settings-view").addEventListener("click", () => {
  navigationVersion++;
  call("personal_avatar").then(image => profileAvatar.reset(image, state.settings.nickname)).catch(err => reportError("读取个人头像失败", err));
  call("global_relay_disabled").then((value) => { $("global-no-relay").checked = value; }).catch(err => reportError("读取中继设置失败", err));
  state.view = "settings";
  renderAll();
});
$("global-no-relay").onchange = async (event) => {
  const input = event.target;
  input.disabled = true;
  try { await call("set_relay_disabled", { groupId: null, disabled: input.checked }); }
  catch (err) { reportError("切换中继时遇到问题", err); input.checked = await call("global_relay_disabled"); }
  finally { input.disabled = false; }
};
$("save-settings").addEventListener("click", async () => {
  const save = $("save-settings");
  if (save.disabled) return;
  save.disabled = true;
  state.settings.nickname = cleanNickname($("nickname").value);
  state.settings.sendKey = $("send-key").value;
  state.settings.closeToTray = $("close-to-tray").checked;
  state.settings.notificationsEnabled = $("notifications-enabled").checked;
  state.settings.trayPreview = $("tray-preview").checked;
  state.settings.retainInstaller = $("retain-installer").checked;
  try {
    if (profileAvatar.dirty) { await call("set_personal_avatar", {image: profileAvatar.image}); profileAvatar.reset(profileAvatar.image, state.settings.nickname); }
    await saveSettings();
    const groups = (await call("list_saved_groups")).filter((group) => group.status === "connected");
    const nickname = senderNickname();
    const results = await Promise.allSettled(groups.map((group) => call("announce_nickname", { groupId: group.group_id, nickname })));
    const failed = groups.flatMap((group, i) => results[i].status === "rejected"
      ? [{ group, reason: results[i].reason }] : []);
    if (failed.length) {
      const names = failed.map(({ group }) => group.group_name).join("、");
      const details = failed.map(({ group, reason }) => `${group.group_name}（${group.group_id}）：${reason}`).join("\n");
      reportError(`设置已保存，以下群的昵称未同步：${names}。可重新保存。`, details);
    } else {
      setStatus("设置已保存");
    }
    await refreshMembers();
  } catch (err) {
    reportError("设置未完全生效，请重新保存", err);
  } finally {
    save.disabled = false;
  }
});

$("send-text").addEventListener("submit", async (event) => {
  event.preventDefault();
  const content = $("message-input").value.trim();
  if (!content || !state.selected || state.session.status === "unreachable") { $("message-input").focus(); return; }
  const item = { mine: true, from: state.session?.device_id, content, status: "发送中", kind: "text" };
  const groupId = state.session.group_id;
  const target = state.selected.id || null;
  item.retry = () => deliverText(item, groupId, target);
  pushMessage(activeMessages(), item);
  await deliverText(item, groupId, target);
});

async function deliverText(item, groupId, target) {
  if (state.session?.group_id !== groupId || (state.selected?.id || null) !== target) return;
  if (state.session.status === "unreachable") { setStatus("连接中断，重连后可重新发送。"); return; }
  if (item.sending) return;
  item.sending = true;
  item.issue = null;
  item.status = target && !state.routes.some((r) => r.target_device_id === target) ? "正在查找对方并发送…" : "发送中";
  timeline.update(item);
  if ($("message-input").value.trim() === item.content) $("message-input").value = "";
  const args = { groupId, content: item.content, senderNickname: senderNickname() };
  try {
    item.messageId = target ? await call("send_direct_text", { ...args, targetDeviceId: target }) : await call("send_group_text", args);
    item.status = "已发送";
  } catch (err) {
    const reason = String(err);
    item.status = reason.startsWith("没有已连接的设备") ? "还没有成员在线，请稍后重试" :
      reason.startsWith("暂时联系不到设备") ? "暂时联系不到对方，请稍后重试" : "发送失败";
    item.issue = reportError("消息发送失败", "群组：" + groupId + (target ? "\n接收设备：" + target : "\n群发") + "\n" + err);
    if (state.session?.group_id === groupId && (state.selected?.id || null) === target && !$("message-input").value) $("message-input").value = item.content;
  }
  item.sending = false;
  timeline.update(item);
}

$("message-input").addEventListener("keydown", (event) => {
  if (event.isComposing || event.keyCode === 229 || event.shiftKey) return;
  if (state.settings.sendKey === "enter" && event.key === "Enter" && event.ctrlKey) {
    event.preventDefault();
    const field = event.currentTarget;
    field.setRangeText("\n", field.selectionStart, field.selectionEnd, "end");
    return;
  }
  const sendByEnter = state.settings.sendKey === "enter" && event.key === "Enter" && !event.ctrlKey;
  const sendByCtrlEnter = state.settings.sendKey === "ctrl_enter" && event.key === "Enter" && event.ctrlKey;
  if (!sendByEnter && !sendByCtrlEnter) return;
  event.preventDefault();
  $("send-text").requestSubmit();
});

$("pick-file").addEventListener("click", async () => {
  const selection = state.selected;
  try {
    const path = await call("pick_file");
    if (state.selected === selection && $("file-dialog").open) $("file-path").value = path;
  } catch (err) {
    if (err !== "未选择文件") reportError("选择文件失败", err, $("file-dialog"));
  }
});

async function sendOneFile(path) {
  if (!path || !state.selected) {
    setStatus("请先选择会话和文件。");
    return;
  }
  if (state.session.status === "unreachable") { setStatus("连接中断，重连后可发送文件。"); return; }
  const selection = state.selected;
  // Progress can arrive before send_file returns, even for concurrent files with the same name.
  const file_id = crypto.randomUUID();
  const group_id = state.session.group_id;
  const file_name = path.split(/[\\/]/).at(-1);
  const item = { mine: true, from: state.session.device_id, content: file_name, kind: "file", group_id, file_id, file_name };
  const transfer = { group_id, file_id, file_name, direction: "outgoing", status: "preparing", firstSeen: Date.now(),
    target_device_id: selection.type === "direct" ? selection.id : null, message: item };
  state.transfers.set(file_id, transfer);
  updateFileMessage(transfer);
  pushMessage(activeMessages(), item);
  renderTransfers();
  try {
    const sent = await call("send_file", {
      groupId: group_id,
      fileId: file_id,
      path,
      targetDeviceId: transfer.target_device_id,
      senderNickname: senderNickname(),
    });
    Object.assign(transfer, sent, { status: "done", done_chunks: sent.chunk_count, path });
    if (state.selected === selection && $("file-path").value === path) $("file-path").value = "";
  } catch (err) {
    transfer.status = "failed";
    transfer.error = String(err);
    transfer.failedAt ??= Date.now();
    transfer.issue = reportError("文件发送失败", transfer.error, undefined,
      { key: "file:" + group_id + ":" + file_id, at: transfer.failedAt });
  }
  updateFileMessage(transfer);
  if (group_id === state.session?.group_id) renderTransfers();
}

async function sendFiles(paths) {
  const uniquePaths = [...new Set(paths.filter(Boolean))];
  if (!uniquePaths.length) return;
  if (!state.selected) {
    setStatus("请先选择会话。");
    return;
  }
  const groupId = state.session.group_id;
  const target = state.selected;
  const recipient = target.type === "group" ? groupNameOf(state.session) : displayName(target.id);
  if (state.session.status === "unreachable") { setStatus("连接中断，重连后可发送文件。"); return; }
  const names = uniquePaths.map((path) => path.split(/[\\/]/).at(-1));
  if (!await confirmAction("发送文件", `向「${recipient}」发送 ${uniquePaths.length} 个文件？\n\n${names.join("\n")}`, "发送")) return;
  for (const path of uniquePaths) {
    if (state.session?.group_id !== groupId || state.selected !== target) {
      setStatus("聊天对象已切换，剩余文件未发送。");
      break;
    }
    await sendOneFile(path);
  }
}

function pastedImageName(file) {
  const ext = (file.type || "image/png").split("/").at(-1) || "png";
  return file.name || `pasted-image-${new Date().toISOString().replace(/[:.]/g, "-")}.${ext}`;
}

async function fileToPath(file) {
  const path = file?.path;
  if (path) return path;
  const bytes = Array.from(new Uint8Array(await file.arrayBuffer()));
  return call("save_temp_file", { fileName: pastedImageName(file), bytes });
}

async function pathsFromDataTransfer(dataTransfer) {
  const files = [...(dataTransfer?.files || [])];
  return Promise.all(files.map(fileToPath));
}

async function handleFileDrop(paths) {
  messages.classList.remove("drag-over");
  await sendFiles(paths);
}

messages.addEventListener("dragover", (event) => {
  event.preventDefault();
  messages.classList.add("drag-over");
});

messages.addEventListener("dragleave", () => messages.classList.remove("drag-over"));

async function sendDroppedOrPastedFiles(event) {
  const data = event.clipboardData || event.dataTransfer;
  if (!data?.files.length) return;
  event.preventDefault();
  messages.classList.remove("drag-over");
  const selection = state.selected;
  try {
    const paths = await pathsFromDataTransfer(data);
    if (state.selected === selection) await sendFiles(paths);
    else setStatus("聊天对象已切换，文件未发送。");
  } catch (err) {
    reportError("读取待发送文件失败", err);
  }
}

messages.addEventListener("drop", sendDroppedOrPastedFiles);
$("chat-pane").addEventListener("paste", sendDroppedOrPastedFiles);

const currentWebview = tauri?.webview?.getCurrentWebview?.();
currentWebview?.onDragDropEvent?.((event) => {
  const { type, position, paths } = event.payload;
  const hit = position && document.elementFromPoint(position.x / devicePixelRatio, position.y / devicePixelRatio);
  const inChat = state.view === "chat" && state.selected && !document.querySelector("dialog[open]") && messages.contains(hit ?? null);
  messages.classList.toggle("drag-over", Boolean(inChat && (type === "over" || type === "enter")));
  if (type === "drop" && inChat) void handleFileDrop(paths || []);
});

$("send-file").addEventListener("submit", async (event) => {
  event.preventDefault();
  const path = $("file-path").value.trim();
  if (!path) return;
  closeDialog("file-dialog");
  await sendOneFile(path);
});

if (listen) {
  for (const name of [
    "mesh://neighbor-online",
    "mesh://neighbor-offline",
    "mesh://message-received",
    "mesh://member-changed",
    "mesh://transfer-progress",
    "mesh://groups-changed",
    "mesh://update-progress",
    "mesh://update-package-ready",
    "mesh://notification-opened",
    "mesh://desktop-error",
  ]) {
    listen(name, ({ payload }) => {
      log(name, payload);
      if (name === "mesh://desktop-error") return reportError(payload.operation, payload.error);
      if (name === "mesh://groups-changed") {
        void loadSavedGroups().then(refreshMembers);
        return;
      }
      if (name === "mesh://notification-opened") {
        void openNotificationTarget(payload);
        return;
      }
      if (name === "mesh://message-received") return addIncoming(payload.message, payload.group_id);
      if (name === "mesh://transfer-progress") return rememberTransfer(payload);
      if (name === "mesh://update-package-ready") return markUpdatePackageReady(payload);
      if (name === "mesh://neighbor-offline") markInterruptedTransfers(payload.group_id, payload.neighbor_id);
      if (payload?.group_id && payload.group_id !== state.session?.group_id) {
        if (name === "mesh://member-changed") tray.refreshSender(payload.group_id, payload.device_id);
        return;
      }
      if (name === "mesh://member-changed" && payload.nickname_updated) {
        const nickname = cleanNickname(payload.nickname);
        if (nickname) state.nicknames.set(payload.device_id, nickname);
        else state.nicknames.delete(payload.device_id);
      }
      if (name === "mesh://neighbor-offline") {
        if (state.session?.role === "leaf") {
          updateSessionStatus("unreachable");
          renderConversation();
          setStatus(reconnectNotice);
        }
      }
      if (name === "mesh://neighbor-online" && state.session?.role === "leaf") {
        updateSessionStatus("connected");
        renderConversation();
      }
      if (name === "mesh://member-changed" || name.includes("neighbor")) refreshMembers();
      if (name === "mesh://update-progress") {
        const total = payload.contentLength ? `/${formatBytes(payload.contentLength)}` : "";
        setStatus(payload.finished ? "更新已下载，正在安装..." : `更新下载中：${formatBytes(payload.downloaded)}${total}`);
      }
    });
  }
}

$("nickname").value = state.settings.nickname;
$("send-key").value = state.settings.sendKey;
$("close-to-tray").checked = state.settings.closeToTray;
$("notifications-enabled").checked = state.settings.notificationsEnabled;
$("tray-preview").checked = state.settings.trayPreview;
$("retain-installer").checked = state.settings.retainInstaller;
renderSendHint();
void syncDesktopSettings().catch((err) => reportError("应用桌面设置失败", err));

call("app_version")
  .then((version) => {
    const label = `v${version}`;
    document.title = `LAN Mesh ${label}`;
    $("title-version").textContent = label;
    $("settings-version").textContent = label;
  })
  .catch((err) => recordIssue("读取版本号失败", err));

renderAll();
loadNetworkInterfaces();
loadSavedGroups();
checkForUpdate({ silent: true });
