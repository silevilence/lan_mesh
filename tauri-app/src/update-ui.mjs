import { $, emptyItem } from "./dom.mjs";
import { confirmAction, recordIssue, reportError, setStatus } from "./feedback.mjs";

export function setupUpdates({ call, state, formatBytes }) {
  let availableUpdate = null;
  let sharing = false;
  const shareDialog = $("share-update-dialog");
  const selectedGroups = () => [...$("share-update-groups").querySelectorAll("input:checked:not(:disabled)")];
  async function installReceivedUpdate(item) {
    const source = item.from ? item.from.slice(0, 8) : "未知设备";
    const message = [
      `确认安装来自局域网设备 ${source} 的更新包 v${item.version}？`,
      "程序将退出并启动本地安装程序。",
      "文件已通过完整性校验。应用尚未验证发布者签名，请确认你信任发送人和安装包来源。",
    ].join("\n\n");
    if (!await confirmAction("安装群内更新包", message, "安装更新")) return;
    try {
      await call("install_received_update_package", { fileId: item.file_id });
    } catch (err) {
      reportError("无法安装更新包", err);
    }
  }

  async function checkForUpdate({ silent = false } = {}) {
    if ($("check-update").disabled) return;
    $("check-update").disabled = true;
    try {
      if (!silent) setStatus("正在检查更新...");
      const update = availableUpdate || await call("check_update");
      availableUpdate = update;
      $("online-update-status").textContent = update ? "在线可用版本：v" + update.version : "当前已是最新版本。";
      $("check-update").title = update ? "查看版本 " + update.version + " 的更新说明" : "检查是否有新版本";
      $("check-update").textContent = update ? "查看更新" : "检查更新";
      if (!update) {
        if (!silent) setStatus("已是最新版本");
        return;
      }

      if (silent) {
        setStatus("发现新版本 " + update.version + "，可在设置中查看。");
        return;
      }
      $("update-notes-heading").textContent = "软件更新 v" + update.version;
      $("update-date").textContent = update.date ? "发布时间：" + update.date : "";
      $("update-date").hidden = !update.date;
      $("update-notes").textContent = String(update.body ?? "").trim() || "此版本没有提供更新说明。";
      $("update-notes-dialog").showModal();
    } catch (err) {
      $("online-update-status").textContent = "暂时无法检查在线版本，可以重新检查。";
      if (silent) recordIssue("自动检查更新失败", err);
      else reportError("检查更新失败", err);
    } finally {
      $("check-update").disabled = false;
    }
  }

  $("defer-update").onclick = () => {
    $("update-notes-dialog").close();
    setStatus("已暂不安装，可在设置中再次查看更新。");
  };
  $("confirm-install-update").onclick = async () => {
    if (!availableUpdate || $("check-update").disabled) return;
    $("update-notes-dialog").close();
    $("check-update").disabled = true;
    setStatus("正在下载更新 v" + availableUpdate.version);
    try {
      await call("install_update");
    } catch (err) {
      availableUpdate = null;
      $("online-update-status").textContent = "下载安装未完成，请重新检查更新。";
      $("check-update").textContent = "检查更新";
      $("check-update").title = "重新检查更新";
      reportError("下载安装更新失败，请重新检查更新", err);
    } finally {
      $("check-update").disabled = false;
    }
  };

  async function readRetainedPackage() {
    const update = await call("get_retained_update_package");
    $("retained-package-status").textContent = update
      ? `本机保留的安装包：v${update.version} · ${update.fileName} · ${formatBytes(update.totalSize)}`
      : "本机还没有可分享的安装包。开启“保留安装包”并保存设置，下次通过应用更新时会自动保留。";
    return update;
  }
  $("open-settings-view").addEventListener("click", () => {
    readRetainedPackage().catch((err) => reportError("无法读取保留安装包", err));
  });

  async function openShareUpdateDialog() {
    if (sharing || $("share-update-package").disabled) return;
    $("share-update-package").disabled = true;
    try {
      const update = await readRetainedPackage();
      if (!update || state.view !== "settings") return;
      $("share-update-summary").textContent = `将分享更新包 v${update.version} · ${update.fileName} · ${formatBytes(update.totalSize)}`;
      const groups = $("share-update-groups");
      groups.innerHTML = "";
      for (const group of state.savedGroups) {
        const label = document.createElement("label");
        label.className = "check-row item";
        const input = document.createElement("input");
        input.type = "checkbox";
        input.name = "share-update-group";
        input.value = group.group_id;
        input.disabled = group.status !== "connected";
        const name = document.createElement("span");
        name.textContent = `${group.group_name} · ${group.status === "connected" ? "可发送" : "当前不可连接"}`;
        label.append(input, name);
        groups.append(label);
      }
      if (!state.savedGroups.some((group) => group.status === "connected")) groups.append(emptyItem("请先连接一个群组，再来分享更新包。"));
      $("confirm-share-update").disabled = true;
      $("confirm-share-update").textContent = "发送到所选群组";
      shareDialog.showModal();
    } catch (err) {
      reportError("无法读取保留安装包", err);
    } finally {
      $("share-update-package").disabled = false;
    }
  }

  async function shareRetainedUpdatePackage(event) {
    event.preventDefault();
    const selected = selectedGroups();
    const groupIds = selected.map((input) => input.value);
    if (!groupIds.length) return;
    const send = $("confirm-share-update");
    if (send.disabled || sharing) return;
    sharing = true;
    const inputs = [...$("share-update-groups").querySelectorAll("input:not(:disabled)")];
    for (const input of inputs) input.disabled = true;
    send.disabled = true;
    send.textContent = "正在发送…";
    try {
      const result = await call("share_retained_update_package", { groupIds });
      const failed = result.failed_groups || [];
      const failures = [];
      for (const input of selected) {
        const group = state.savedGroups.find((item) => item.group_id === input.value);
        const name = group?.group_name || input.value;
        const needsRetry = failed.includes(input.value);
        input.checked = needsRetry;
        input.disabled = !needsRetry;
        input.nextElementSibling.textContent = name + (needsRetry ? " · 发送失败" : " · 已发送");
        if (needsRetry) {
          const reason = result.errors?.find((error) => error.startsWith(input.value)) || "";
          failures.push(`${name}（${input.value}） ${reason.replace(input.value + ": ", "")}`);
        }
      }
      const summary = `已向 ${result.shared.length} 个群组发送更新包`;
      if (failures.length) {
        reportError(`${summary}，${failures.length} 个群组失败，可重试。`, failures.join("\n"), shareDialog);
        send.textContent = "仅重试失败群组";
      } else {
        shareDialog.close();
        setStatus(summary);
      }
    } catch (err) {
      for (const input of inputs) input.disabled = false;
      send.textContent = "重试发送";
      reportError("分享更新包失败，可重试", err, shareDialog);
    } finally {
      sharing = false;
      send.disabled = !selectedGroups().length;
    }
  }

  $("check-update").addEventListener("click", () => checkForUpdate());
  $("share-update-package").addEventListener("click", () => openShareUpdateDialog());
  $("share-update-groups").addEventListener("change", () => {
    $("confirm-share-update").disabled = !selectedGroups().length;
  });
  $("share-update-form").addEventListener("submit", shareRetainedUpdatePackage);
  return { checkForUpdate, installReceivedUpdate };
}
