import { avatarEditor, paintAvatar } from "./avatars.mjs";
import { $, emptyItem } from "./dom.mjs";
import { groupExitLabel, visibleMembers } from "./ui-model.mjs";

// Existing rows keep their positions. A newly discovered device or transfer is
// appended, even if its name or ID sorts before the item under the pointer.
function listView(host) {
  const rows = new Map();
  return (items, keyOf, make, placeholder) => {
    const keys = new Set();
    for (const item of items) {
      const key = keyOf(item);
      keys.add(key);
      let row = rows.get(key);
      if (!row) {
        row = make();
        rows.set(key, row);
        host.querySelector(":scope > .muted")?.remove();
        host.append(row.node);
      }
      row.update(item);
    }
    for (const [key, row] of rows) {
      if (keys.has(key)) continue;
      row.node.remove();
      rows.delete(key);
    }
    if (!rows.size && host.firstChild?.textContent !== placeholder) host.replaceChildren(emptyItem(placeholder));
  };
}

function button(label, className) {
  const node = document.createElement("button");
  node.type = "button";
  node.className = className;
  node.textContent = label;
  return node;
}

function contactRow(withOptions) {
  const node = document.createElement("div");
  node.className = "contact-row";
  const open = button("", "contact");
  const avatar = document.createElement("span");
  avatar.className = "contact-avatar";
  avatar.setAttribute("aria-hidden", "true");
  const lines = document.createElement("span");
  const title = document.createElement("strong");
  const subtitle = document.createElement("small");
  lines.append(title, subtitle);
  open.append(avatar, lines);
  node.append(open);
  const options = withOptions ? button("···", "row-options ghost") : null;
  if (options) node.append(options);
  function label(name, detail, active, kind, image) {
    node.classList.toggle("active", active);
    avatar.classList.toggle("person", kind === "person");
    paintAvatar(avatar, name, image);
    title.textContent = name;
    subtitle.textContent = detail;
    open.title = name + " · " + detail;
    open.setAttribute("aria-current", active ? "true" : "false");
  }
  return { node, open, options, label };
}

export function createSidebar({ state, call, displayName, routeLabel, openGroup, openDirect, activateSavedGroup,
  retrySavedGroup, deleteSavedGroup, openJoinDialog, reviewGroup, showIssue, reportError,
  saveReceivedFile, retryTransfer, formatBytes, transferredBytes, transferSpeed, markConversationRead }) {
  const groups = listView($("session-list"));
  const members = listView($("member-list"));
  const files = listView($("transfers"));
  const listButton = $("back-list");
  const back = $("back-chat");
  const nav = [...document.querySelectorAll(".rail-nav button")];
  const groupAvatar = avatarEditor($("group-avatar-editor"), reportError);
  let managed = null;

  function showList() {
    $("chat-view").classList.add("browsing");
    nav.find((tab) => tab.getAttribute("aria-pressed") === "true").focus({ preventScroll: true });
  }
  function showChat() {
    $("chat-view").classList.remove("browsing");
    back.hidden = !state.selected;
  }
  listButton.onclick = showList;
  back.onclick = () => { showChat(); markConversationRead(); $("message-input").focus(); };
  for (const tab of nav) {
    tab.onclick = () => {
      for (const other of nav) {
        const selected = tab === other;
        other.setAttribute("aria-pressed", String(selected));
        $(other.getAttribute("aria-controls")).hidden = !selected;
      }
    };
  }

  function manage(group) {
    if (!group) return;
    managed = group;
    $("legacy-group-settings").hidden = !(group.created_here && !group.can_manage);
    $("group-avatar-panel").hidden = true;
    $("relay-limit-panel").hidden = true;
    call("group_settings", { groupId: group.group_id }).then(settings => {
      if (managed !== group || !settings) return;
      groupAvatar.reset(settings.avatar, group.group_name);
      $("group-avatar-panel").hidden = !group.can_manage;
      $("relay-limit").value = settings.max_relays;
      $("relay-limit").disabled = !group.can_manage;
      $("save-relay-limit").hidden = !group.can_manage;
      $("relay-limit-panel").hidden = false;
    }).catch(err => { if (group.status === "connected") reportError("读取群设置失败", err); });
    $("group-no-relay").checked = group.relay_disabled || false;
    $("managed-group").textContent = group.group_name || "群组";
    $("leave-button").textContent = groupExitLabel(group);
    $("review-group").hidden = !state.conversations.has(group.group_id);
    $("group-error").hidden = !group.last_error;
    $("group-options").showModal();
  }
  $("save-group-avatar").onclick = async () => {
    if (!groupAvatar.dirty) return;
    try { await call("set_group_avatar", {groupId: managed.group_id, image: groupAvatar.image}); $("group-options").close(); }
    catch (err) { reportError("保存群头像失败", err); }
  };
  $("save-relay-limit").onclick = async () => {
    const input = $("relay-limit");
    if (!input.reportValidity()) return;
    try { await call("set_max_relays", {groupId: managed.group_id, limit: input.valueAsNumber}); $("group-options").close(); }
    catch (err) { reportError("保存中继上限失败", err); }
  };
  $("group-no-relay").onchange = async (event) => {
    const input = event.target;
    input.disabled = true;
    try { await call("set_relay_disabled", { groupId: managed.group_id, disabled: input.checked }); }
    catch (err) { reportError("切换本群中继时遇到问题", err); }
    finally { input.disabled = false; }
  };
  $("chat-options").onclick = () => manage(state.savedGroups.find((g) => g.group_id === state.session?.group_id) || state.session);
  $("group-error").onclick = () => showIssue("连接群组失败 · " + managed.group_name, managed.last_error, "group:" + managed.group_id, managed.last_error_at_ms);
  $("close-options").onclick = () => $("group-options").close();
  $("review-group").onclick = () => {
    $("group-options").close();
    void reviewGroup(managed);
  };
  $("leave-button").onclick = async () => {
    const group = managed;
    const leave = $("leave-button");
    leave.disabled = true;
    try {
      if (await deleteSavedGroup(group) && managed === group && $("group-options").open) $("group-options").close();
    } catch (err) {
      reportError("移除群组失败", err);
    } finally {
      leave.disabled = false;
    }
  };

  function groupRow() {
    const row = contactRow(true);
    row.update = (group) => {
      const saved = group.status !== undefined;
      const current = state.session?.group_id === group.group_id;
      const reachable = group.status === "connected";
      const name = group.group_name || "群聊";
      let detail = saved ? (reachable ? (group.created_here ? "我创建的群组" : "已加入的群组") : "连接中断 · 点击重连") : "附近的群组 · 点击加入";
      if (state.savedGroups.some((g) => g.group_id !== group.group_id && g.group_name === name)) detail += " · " + group.group_id.slice(0, 8);
      const unread = state.conversations.get(group.group_id)?.unread.size > 0;
      row.open.classList.toggle("unread", unread);
      if (unread) detail = "有未读消息 · " + detail;
      row.label(name, detail, current && state.selected?.type === "group", "group", group.settings?.avatar);
      row.options.hidden = !saved;
      row.options.setAttribute("aria-label", "管理群组 " + name);
      row.options.onclick = () => manage(group);
      row.open.onclick = () => {
        if (!saved) return openJoinDialog(group);
        if (!reachable) return retrySavedGroup(group);
        if (current) return openGroup();
        return activateSavedGroup(group);
      };
    };
    return row;
  }
  function renderSessionList() {
    const savedIds = new Set(state.savedGroups.map((group) => group.group_id));
    const nearby = state.relays.filter((g) => !savedIds.has(g.group_id));
    const unread = state.savedGroups.some((g) => state.conversations.get(g.group_id)?.unread.size);
    nav[0].classList.toggle("unread", unread);
    nav[0].setAttribute("aria-label", unread ? "群组，有未读消息" : "群组");
    groups([...state.savedGroups, ...nearby], (group) => group.status === undefined ? group.group_id + group.tcp_addr : group.group_id, groupRow, "还没有群组。可以新建或加入一个群组。");
  }

  function memberRow() {
    const row = contactRow(false);
    row.update = (member) => {
      const self = member.device_id === state.session?.device_id;
      const name = displayName(member.device_id);
      const unread = state.unread?.has(member.device_id);
      row.open.classList.toggle("unread", Boolean(unread));
      const detail = self ? "本机" : (member.previous ? "单聊记录" : member.online ? "在线 · " + routeLabel(member) : "离线");
      row.label(name, unread ? "未读单聊 · " + detail : detail, state.selected?.id === member.device_id, "person", member.avatar);
      row.open.disabled = self;
      row.open.setAttribute("aria-label", self ? name + "，本机" : "与 " + name + " 单聊，" + (unread ? "未读单聊，" : "") + detail);
      row.open.onclick = () => openDirect(member.device_id);
    };
    return row;
  }
  function renderMembers() {
    const unread = [...(state.unread?.keys() || [])].some((key) => key !== "group");
    nav[1].classList.toggle("unread", unread);
    nav[1].setAttribute("aria-label", unread ? "成员，有未读单聊" : "成员");
    const known = new Set(state.members.map((member) => member.device_id));
    const previous = [...state.directMessages.keys()].filter((peer) => !known.has(peer))
      .map((device_id) => ({ device_id, previous: true }));
    members([...visibleMembers(state.members, state.directMessages, state.unread || new Set()), ...previous], (m) => state.session.group_id + m.device_id, memberRow, state.session ? "暂无群成员。" : "打开群组后可查看成员。");
  }

  function transferRow() {
    const node = document.createElement("div");
    node.className = "transfer-row";
    const title = document.createElement("strong");
    const detail = document.createElement("small");
    const progress = document.createElement("progress");
    const actions = document.createElement("div");
    const inspect = button("错误详情", "secondary mini");
    const retry = button("续传", "secondary mini");
    const save = button("另存为", "secondary mini");
    actions.append(inspect, retry, save);
    node.append(title, detail, progress, actions);
    function update(item) {
      const name = item.file_name || item.file_id.slice(0, 8);
      const incoming = item.direction === "incoming";
      const failed = item.status === "failed";
      title.textContent = (incoming ? "接收 " : "发送 ") + name;
      title.title = title.textContent;
      const channel = item.target_device_id ? "单聊" : "群聊";
      const peer = incoming ? displayName(item.from) : (item.target_device_id ? displayName(item.target_device_id) : "全体成员");
      const label = incoming ? "来自" : "发给";
      const size = formatBytes(transferredBytes(item)) + " / " + formatBytes(item.total_size);
      const statuses = { failed: item.error?.startsWith("hash mismatch:") ? "校验失败" : "传输中断",
        interrupted: "上次传输的连接已断开", requesting: "正在请求续传", waiting: "已请求续传，等待分片",
        done: item.exported ? "已另存" : "已完成" };
      detail.textContent = channel + " · " + label + peer + "\n" + size + " · " +
        (statuses[item.status] || formatBytes(Math.round(transferSpeed(item))) + "/s");
      detail.title = detail.textContent;
      progress.setAttribute("aria-label", title.textContent);
      progress.max = item.chunk_count || 1;
      progress.value = item.done_chunks || 0;
      inspect.hidden = !failed;
      retry.hidden = !(failed || item.status === "interrupted" || item.status === "waiting") || item.done_chunks >= item.chunk_count;
      save.hidden = !incoming || item.status !== "done" || !item.path;
      const issueKey = "file:" + item.group_id + ":" + item.file_id;
      inspect.onclick = () => showIssue("文件传输失败 · " + name, item.error || "连接中断", issueKey, item.failedAt);
      save.onclick = () => saveReceivedFile(item);
      retry.onclick = async () => {
        try { await retryTransfer(item); }
        catch (err) {
          if (item.status === "done") return;
          item.status = "failed";
          item.error = String(err);
          item.failedAt = Date.now();
          reportError("文件续传失败", item.error, undefined, { key: issueKey, at: item.failedAt,
            context: "群组：" + item.group_id + "\n文件：" + name + " (" + item.file_id + ")" });
          renderTransfers();
        }
      };
    }
    return { node, update };
  }
  function renderTransfers() {
    files(state.transfers.values(), (item) => item.group_id + item.file_id, transferRow, "暂无文件传输。");
  }
  return { renderSessionList, renderMembers, renderTransfers, showChat };
}
