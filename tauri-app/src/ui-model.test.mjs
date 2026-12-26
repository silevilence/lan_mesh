import test from "node:test";
import assert from "node:assert/strict";
import {
  canResume,
  conversationPresentation,
  displayName,
  decodeShare,
  encodeShare,
  fileMessageState,
  groupExitLabel,
  missingChunks,
  routeLabel,
  syncMemberNicknames,
  visibleMembers,
} from "./ui-model.mjs";

test("file progress keeps incomplete attachments unavailable until verification", () => {
  const transfer = { direction: "incoming", status: "running", done_chunks: 2, chunk_count: 3,
    path: "cache/notes.txt", preview_id: "notes" };
  assert.deepEqual(fileMessageState(transfer), { status: "接收中", percent: 66 });
  transfer.done_chunks = 3;
  assert.deepEqual(fileMessageState(transfer), { status: "接收中", percent: 99 });
  transfer.status = "done";
  assert.equal(fileMessageState(transfer).percent, undefined);
  assert.equal(fileMessageState(transfer).preview_id, "notes");
  assert.equal(fileMessageState(transfer).path, transfer.path);
});

test("the file card and transfer panel can retry all chunks after a hash mismatch", () => {
  const transfer = { direction: "incoming", status: "failed", error: "hash mismatch: bad data",
    chunk_count: 3, done_chunks: 0, chunks: new Set() };
  assert.deepEqual(fileMessageState(transfer), { status: "校验失败", percent: 0 });
  assert.equal(canResume(transfer), true);
  assert.deepEqual(missingChunks(transfer), [0, 1, 2]);
  transfer.status = "requesting";
  assert.equal(canResume(transfer), false);
});

test("a device is direct only when the neighbor identifies itself as that device", () => {
  const member = { device_id: "remote", online: true };
  const routes = [{ target_device_id: "remote", path: ["self", "remote"], next_hop: "hop" }];
  assert.equal(routeLabel(member, routes, [{ neighbor_id: "hop", device_id: "remote" }]), "直接连接");
  assert.equal(routeLabel(member, routes, [{ neighbor_id: "hop", device_id: "relay" }]), "经中继连接");
  assert.equal(routeLabel(member, routes, [{ neighbor_id: "hop", device_id: null }]), "路径待确认");
});

test("an online member supersedes its stale offline row after reconnect", () => {
  const members = [
    { device_id: "old-id", nickname: "虚拟云", online: false },
    { device_id: "new-id", nickname: "虚拟云", online: true },
  ];
  assert.deepEqual(visibleMembers(members), [members[1]]);
  assert.deepEqual(visibleMembers(members, new Map([["old-id", []]])), members);
  assert.deepEqual(visibleMembers(members, new Map(), new Set(["old-id"])), members);
});

test("the local member can use its synchronized nickname when settings are empty", () => {
  const nicknames = new Map([["self-id", "虚拟云"]]);
  assert.equal(displayName("self-id", {
    sessionDeviceId: "self-id",
    settingsNickname: "",
    nicknames,
  }), "虚拟云(self-id)");
});

test("a blank member snapshot does not erase a nickname learned from a message", () => {
  const nicknames = new Map([["peer-id", "虚拟云"]]);
  syncMemberNicknames(nicknames, [{ device_id: "peer-id", nickname: null }]);
  assert.equal(nicknames.get("peer-id"), "虚拟云");
});

test("direct chat shows the synchronized name and returns to group chat", () => {
  const nicknames = new Map([["peer-id", "虚拟云"]]);
  const nameOf = (deviceId) => displayName(deviceId, {
    sessionDeviceId: "self-id",
    settingsNickname: "Surface",
    nicknames,
  });
  assert.deepEqual(
    conversationPresentation(
      { role: "leaf", group_name: "测试群组" },
      { type: "direct", id: "peer-id" },
      nameOf,
    ),
    {
      title: "单聊 虚拟云(peer-id)",
      leaveLabel: "返回群聊",
      leaveAction: "open-group",
    },
  );
});

test("both invitation copy buttons produce usable input, including Chinese group names", () => {
  const group = { group_name: "设计讨论 lanmesh:abcd", group_id: "group", relay_addrs: ["192.168.1.2:8080"] };
  const code = encodeShare(group);
  assert.deepEqual(decodeShare(code), group);
  assert.deepEqual(decodeShare(code.slice("lanmesh:".length)), group);
  assert.deepEqual(decodeShare(`群组：${group.group_name}\r\n分享码：${code}`), group);
  assert.deepEqual(decodeShare(`分享码: ${code}`), group);
  assert.throws(() => decodeShare("lanmesh:无效"));
});

test("the group exit label describes the effect on this device for each role", () => {
  const group = { type: "group" };
  assert.equal(conversationPresentation({ role: "relay" }, group).leaveLabel, "停止本机中继");
  assert.equal(groupExitLabel({ role: "relay", status: "unreachable" }), "从本机移除群组");
  assert.equal(conversationPresentation({ role: "leaf" }, group).leaveLabel, "退出群组");
});
