"""Run against prepare-dist.ps1 output using Python Playwright and an installed Edge."""
from contextlib import contextmanager
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread

from playwright.sync_api import expect, sync_playwright


class Assets(SimpleHTTPRequestHandler):
    extensions_map = {".mjs": "text/javascript", ".js": "text/javascript"}

    def log_message(self, *args):
        pass


@contextmanager
def frontend():
    directory = Path(__file__).resolve().parents[1] / "dist"
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(Assets, directory=str(directory))) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            worker.join()


BRIDGE = """
window.group = {group_id:"g", device_id:"self", group_name:"项目讨论", role:"relay", status:"connected"};
window.members = [{device_id:"peer", online:true, nickname:"同事"}];
window.saved = [group];
window.calls = [];
window.sends = [];
window.errors = {};
const handlers = {};
window.emit = (name, data) => handlers[name]({payload:{group_id:"g", ...data}});
window.message = (content, at) => emit("message-received", {message:{type:"text",
  header:{source_device_id:"peer", timestamp_ms:at}, payload:{content}}});
window.__TAURI__ = {
  event: {listen: (name, fn) => {handlers[name.slice(7)] = fn}},
  core: {convertFileSrc: (token) => "/fixture/" + token, invoke: async (name, args) => {
    calls.push([name, args]);
    if (errors[name]) throw errors[name];
    switch (name) {
      case "list_saved_groups": return structuredClone(saved);
      case "retry_saved_group":
      case "activate_saved_group": return structuredClone(saved.find(g => g.group_id === args.groupId));
      case "get_members": return members.slice();
      case "get_connection_status": return {routes:[]};
      case "list_network_interfaces": return [];
      case "pick_file": throw "读取失败";
      case "send_file": return new Promise((resolve, reject) => sends.push({args, resolve, reject}));
      case "app_version": return "0.4.1";
      case "check_update": return new Promise(resolve => {
        window.finishUpdateCheck = () => resolve({version:"2.0.0", body:"测试更新"});
      });
    }
  }}
};
"""


def rectangles(page, selectors):
    return {s: page.locator(s).bounding_box() for s in selectors}


def exercise_recovery(page):
    click = page.click
    page.evaluate("""() => {
      members[0].online = false;
      members[1].nickname = members[0].nickname;
      emit("message-received", {message:{type:"text", header:{
        source_device_id:"peer", target:{kind:"device",device_id:"self"}}, payload:{content:"原设备的私聊"}}});
      emit("member-changed",{});
    }""")
    click("[data-panel=members]")
    original = page.locator("#member-list .contact").filter(has_text="(peer)")
    expect(original).to_contain_text("未读单聊")
    original.click()
    expect(page.locator("#messages")).to_contain_text("原设备的私聊")
    page.evaluate("errors.send_direct_text = '暂时联系不到设备 peer，请等对方上线后重试'")
    page.fill("#message-input", "回应原设备")
    page.press("#message-input", "Control+Enter")
    expect(page.locator("#message-input")).to_have_value("回应原设备")
    expect(page.locator("#messages")).to_contain_text("暂时联系不到对方")
    page.evaluate("delete errors.send_direct_text")
    click("#messages button:has-text('重新发送')")
    assert page.evaluate("calls.filter(c => c[0]==='send_direct_text').at(-1)[1].targetDeviceId") == "peer"

    page.evaluate("""() => {
      saved.push({...group, group_id:'b', group_name:'后台群', role:'leaf'});
      emit('groups-changed',{});
      for (const group_id of ['g','b']) emit('transfer-progress', {
        group_id,file_id:'x',file_name:'断线验收.pdf',from:'peer',direction:'incoming',
        neighbor_id:'hop',status:'running',chunk_index:0,chunk_count:2,total_size:20
      });
      emit('neighbor-offline',{neighbor_id:'other'});
      emit('neighbor-offline',{group_id:'b',neighbor_id:'hop'});
    }""")
    click("[data-panel=files]")
    row = page.locator("#transfers .transfer-row").filter(has_text="断线验收.pdf")
    expect(row.get_by_text("续传", exact=True)).to_be_hidden()
    click("[data-panel=groups]")
    page.locator("#session-list .contact").filter(has_text="后台群").click()
    expect(page.locator("#peer-title")).to_have_text("后台群")
    click("[data-panel=files]")
    expect(row).to_contain_text("来自")
    expect(row).to_contain_text("上次传输的连接已断开")
    page.evaluate("errors.request_file_resume = '暂时不可达'")
    row.get_by_text("续传", exact=True).click()
    expect(row).to_contain_text("传输中断")
    page.evaluate("delete errors.request_file_resume")
    row.get_by_text("续传", exact=True).click()
    expect(row).to_contain_text("等待分片")
    assert page.evaluate("calls.filter(c=>c[0]==='request_file_resume').at(-1)[1].missingChunks") == [1]
    page.fill("#message-input", "断线草稿")
    page.evaluate("() => {saved[1].status='unreachable'; emit('neighbor-offline',{group_id:'b',neighbor_id:'hop'}); emit('groups-changed',{});}")
    expect(page.locator("#send-text button[type=submit]")).to_be_disabled()
    expect(page.locator("#peer-subtitle")).to_contain_text("重连后可发送")
    status = page.locator("#status")
    expect(status).to_contain_text("连接暂时中断")
    page.evaluate("emit('neighbor-online',{group_id:'g'})")
    expect(status).to_contain_text("连接暂时中断")
    page.evaluate("() => {saved[1].status='connected'; emit('neighbor-online',{group_id:'b',neighbor_id:'new'});}")
    expect(status).to_have_text("")
    expect(status).to_have_attribute("title", "")
    page.evaluate("emit('neighbor-offline',{group_id:'b'})")
    expect(status).to_contain_text("连接暂时中断")
    page.evaluate("emit('groups-changed',{})")
    expect(status).to_have_text("")
    page.evaluate("""() => {
      emit('neighbor-offline',{group_id:'b'});
      emit('desktop-error',{operation:'文件保存失败',error:'test'});
      emit('neighbor-online',{group_id:'b'});
    }""")
    expect(status).to_have_text("文件保存失败")
    expect(page.locator("#send-text button[type=submit]")).to_be_enabled()
    expect(page.locator("#message-input")).to_have_value("断线草稿")
    page.evaluate("""() => {
      for (const [file_id, from] of [['aa','peer'],['bb','aaa']]) emit('transfer-progress',{
        group_id:'b',file_id,from,direction:'incoming',target_device_id:'self',status:'done',
        chunk_count:1,chunk_index:0,total_size:10,file_name:'同名.pdf',path:file_id+'/同名.pdf'
      });
    }""")
    copies = page.locator("#transfers .transfer-row").filter(has_text="同名.pdf")
    expect(copies.nth(0)).to_contain_text("peer")
    expect(copies.nth(1)).to_contain_text("aaa")
    copies.nth(1).get_by_text("另存为", exact=True).click()
    assert page.evaluate("calls.filter(c=>c[0]==='save_file_as').at(-1)[1].path") == "bb/同名.pdf"
    click("#chat-options")
    click("#leave-button")
    confirmation = page.locator("#action-dialog")
    expect(confirmation).to_contain_text("1 个接收文件未另存")
    expect(confirmation).to_contain_text("退出群组")
    expect(confirmation).to_contain_text("1 个会话有未发送的草稿")
    confirmation.get_by_text("取消", exact=True).click()
    click("#review-group")
    expect(page.locator("#message-input")).to_have_value("断线草稿")
    click("[data-panel=groups]")
    page.locator("#session-list .contact-row").filter(has_text="项目讨论").locator(".row-options").click()
    expect(page.locator("#leave-button")).to_have_text("停止本机中继")
    click("#leave-button")
    expect(confirmation).to_contain_text("依赖本机的成员可能断线")
    page.keyboard.press("Escape")
    assert not page.evaluate("calls.some(c=>['close_session','delete_saved_group'].includes(c[0]))")
    click("#leave-button")
    click("#action-accept")
    expect(confirmation).not_to_be_visible()
    page.wait_for_function("calls.some(c => c[0] === 'delete_saved_group' && c[1].groupId === 'g')")
    print("960px: original DM recipient, reconnect draft, per-link transfer recovery, duplicate names and exit consequences")


def exercise_file_progress(page):
    page.click("#session-list .contact")
    page.evaluate("""() => {
      window.receive = (chunk_index, status = 'running') => emit('transfer-progress', {
        file_id:'in', file_name:'笔记.txt', from:'peer', direction:'incoming', neighbor_id:'hop',
        chunk_index, chunk_count:4, total_size:200000, status,
        path:status === 'done' ? 'cache/笔记.txt' : null, preview_id:status === 'done' ? 'text' : null,
      });
      receive(2); receive(2);
    }""")
    cards = page.locator("#messages .attachment-card")
    expect(cards).to_have_count(1)
    bar = cards.get_by_role("progressbar", name="接收 笔记.txt")
    expect(bar).to_be_visible()
    expect(bar).to_have_attribute("value", "25")
    expect(page.locator("#messages button")).to_have_count(0)
    page.evaluate("() => { receive(0); emit('neighbor-offline', {neighbor_id:'hop'}); }")
    expect(cards).to_contain_text("50%")
    cards.get_by_role("button", name="续传").click()
    expect(page.locator("#messages")).to_contain_text("等待分片")
    assert page.evaluate("calls.find(c => c[0] === 'request_file_resume')[1].missingChunks") == [1, 3]
    page.evaluate("() => { receive(1); receive(3,'done'); receive(1); }")
    expect(cards).to_have_count(1)
    expect(bar).to_have_count(0)
    expect(cards.get_by_role("button", name="查看文本")).to_be_visible()
    page.locator("#messages").get_by_role("button", name="另存为").click()
    expect(page.locator("#messages")).to_contain_text("已另存")

    page.click("[data-panel=members]")
    page.click("#member-list .contact")
    page.evaluate("""() => {
      window.sendChunk = (n, chunk_index) => {
        const {args, resolve} = sends[n];
        const payload = {file_id:args.fileId, group_id:args.groupId, target_device_id:args.targetDeviceId,
          direction:'outgoing', file_name:'同名.txt', chunk_index, chunk_count:4, total_size:200000,
          status:chunk_index === 3 ? 'done' : 'running'};
        emit('transfer-progress',payload);
        if (chunk_index === 3) resolve({file_id:args.fileId, chunk_count:4, total_size:200000, preview_id:'sent'});
      };
    }""")
    for path in ["a/同名.txt", "b/同名.txt"]:
        page.click("#attach-file")
        page.fill("#file-path", path)
        page.click("#send-file button[type=submit]")
    expect(cards).to_have_count(2)
    assert page.evaluate("sends.every(s => s.args.fileId && s.args.targetDeviceId === 'peer') && sends[0].args.fileId !== sends[1].args.fileId")
    page.evaluate("() => { sendChunk(1,0); sendChunk(0,0); sendChunk(1,1); }")
    expect(cards.first).to_contain_text("25%")
    expect(cards.last).to_contain_text("50%")
    page.click("#back-group")
    page.evaluate("() => { sendChunk(1,2); sendChunk(1,3); }")
    expect(cards).to_have_count(1)
    expect(cards).to_contain_text("笔记.txt")
    page.click("#member-list .contact")
    expect(cards).to_have_count(2)
    expect(cards.first.get_by_role("progressbar")).to_have_attribute("value", "25")
    expect(cards.last.get_by_role("progressbar")).to_have_count(0)
    expect(cards.last.get_by_role("button", name="查看文本")).to_be_visible()
    page.evaluate("() => { sends[0].reject('连接失败'); }")
    expect(cards.first.get_by_role("button", name="续传")).to_be_visible()
    cards.first.get_by_role("button", name="续传").click()
    assert page.evaluate("calls.find(c => c[0] === 'resume_file_transfer')[1].missingChunks") == [1, 2, 3]
    page.evaluate("() => { sendChunk(0,1); sendChunk(0,2); sendChunk(0,3); }")
    expect(cards.get_by_role("progressbar")).to_have_count(0)
    expect(page.locator("#messages small")).to_have_text(["已发送", "已发送"])
    page.evaluate("errors.send_file = '文件不存在'")
    page.click("#attach-file")
    page.fill("#file-path", "不存在.txt")
    page.click("#send-file button[type=submit]")
    expect(page.locator("#messages small").last).to_have_text("发送失败")
    expect(cards.last.get_by_role("progressbar")).to_have_count(0)
    expect(cards.last.get_by_role("button", name="续传")).to_have_count(0)
    print("Inline file progress, duplicate chunks, resume, completion, concurrent same-name sends and chat switching")


def exercise_previews(page):
    page.click("#session-list .contact")
    data = ("<script>这是纯文本</script>" + "a" * 65536 + "下一页").encode()
    def serve_text(route):
        start, end = map(int, route.request.headers["range"][6:].split("-"))
        route.fulfill(status=206, body=data[start:end + 1], content_type="text/plain")
    page.route("**/fixture/text", serve_text)
    page.route("**/fixture/image", lambda r: r.fulfill(
        path=str(Path(__file__).resolve().parents[1] / "src-tauri/icons/32x32.png"), content_type="image/png"))
    clip = Path(__file__).resolve().parents[2] / "android-app/app/src/androidTest/assets/preview.mp4"
    page.route("**/fixture/video", lambda r: r.fulfill(path=str(clip), content_type="video/mp4"))
    page.evaluate("""size => {
      for (const [id, name] of [["text","文档.HTML"],["image","截图.PNG"],["video","录像.mp4"],["archive","归档.zip"]]) {
        emit("transfer-progress",{file_id:id,file_name:name,from:"peer",direction:"incoming",status:"done",
          chunk_count:1,chunk_index:0,total_size:size,path:"cache/"+name,preview_id:id === "archive" ? null : id});
      }
    }""", len(data))
    cards = page.locator("#messages .attachment-card")
    expect(cards).to_have_count(4)
    expect(cards.last).to_contain_text("归档.zip")
    expect(cards.last.locator("button")).to_have_count(0)
    page.get_by_role("button", name="查看文本").click()
    body = page.locator("#preview-body")
    expect(body).to_contain_text("<script>这是纯文本</script>")
    page.click("#more-preview")
    expect(body).to_contain_text("下一页")
    page.click("#save-preview")
    assert page.evaluate("calls.filter(c => c[0] === 'save_file_as').at(-1)[1].path") == "cache/文档.HTML"
    page.keyboard.press("Escape")
    page.get_by_role("button", name="查看图片").click()
    page.wait_for_function("document.querySelector('#preview-body img')?.naturalWidth === 32")
    page.click("#close-preview")
    # A PNG with padding exercises the multi-range path without adding a large fixture.
    png = (Path(__file__).resolve().parents[1] / "src-tauri/icons/32x32.png").read_bytes()
    reads = []
    def serve_large(route):
        start, end = map(int, route.request.headers["range"][6:].split("-"))
        reads.append((start, end))
        route.fulfill(status=206, body=png[start:end + 1].ljust(end - start + 1, b"\x00"), content_type="image/png")
    page.route("**/fixture/large", serve_large)
    page.evaluate("""() => emit("transfer-progress", {file_id:"large", file_name:"大图.png", from:"peer",
      direction:"incoming", status:"done", chunk_count:1, chunk_index:0, total_size:32*1024*1024+1,
      path:"cache/large", preview_id:"large"})""")
    cards.filter(has_text="大图.png").get_by_role("button", name="查看图片").click()
    page.wait_for_function("document.querySelector('#preview-body img')?.naturalWidth === 32")
    assert len(reads) == 33 and reads[-1] == (32 * 1024 * 1024, 32 * 1024 * 1024)
    page.click("#close-preview")
    page.get_by_role("button", name="播放视频").click()
    page.wait_for_function("document.querySelector('#preview-body video')?.currentTime > 0")
    page.click("#close-preview")
    page.route("**/fixture/video", lambda r: r.fulfill(status=404, body=""))
    page.get_by_role("button", name="播放视频").click()
    expect(body).to_contain_text("无法预览")
    page.click("#close-preview")
    print("Attachment types, paged plain text, image decoding, video playback/fallback and cached save")


def exercise(page, width):
    click = page.click
    narrow = width <= 680
    name = "设计评审 · 周五项目二组" if width == 320 else "项目讨论"
    if width == 320:
        page.evaluate("(name) => { group.group_name = name; emit('groups-changed', {}); }", name)
    # Opening a saved conversation enters the chat pane at either breakpoint.
    click("#session-list .contact")
    expect(page.locator("#peer-title")).to_have_text(name)
    if width == 320:
        assert page.locator("#peer-title").evaluate("el => el.scrollWidth <= el.clientWidth")
    expect(page.locator("#send-text button[type=submit]")).to_have_attribute("aria-describedby", "send-hint")
    expect(page.locator("#send-text button[type=submit]")).to_have_attribute("title", "Ctrl+Enter 发送，Enter 换行。")
    field = page.locator("#message-input")
    field.fill("还在写的草稿")
    field.evaluate("e => e.setSelectionRange(2, 4)")
    controls = ["#open-chat-view", "#open-settings-view", "#error-history",
                "#send-text button[type=submit]", "#message-input", "#attach-file", "#chat-options"]
    before = rectangles(page, controls)
    page.evaluate("""() => {
      for (let i=0; i<75; i++) message("讨论记录 " + i, 1000+i);
      emit("desktop-error",{operation:"连接中断，需要重新连接。".repeat(50), error:"offline"});
      emit("member-changed",{});
      emit("groups-changed",{});
      finishUpdateCheck();
    }""")
    expect(page.locator("#status")).to_contain_text("发现新版本")
    expect(field).to_be_focused()
    assert field.input_value() == "还在写的草稿"
    assert field.evaluate("e => [e.selectionStart, e.selectionEnd]") == [2, 4]
    assert rectangles(page, controls) == before

    # Earlier timestamps can arrive late. Preserve the visible message, including
    # its selected text, while an older row is inserted and new rows arrive below.
    anchor = page.get_by_text("讨论记录 31", exact=True)
    anchor.evaluate("""e => {
      e.scrollIntoView({block:'center'});
      const range = document.createRange(); range.selectNodeContents(e);
      getSelection().removeAllRanges(); getSelection().addRange(range);
    }""")
    top = anchor.bounding_box()["y"]
    page.evaluate("() => {message('迟到的消息', 500); message('刚到的消息', 4000)}")
    assert abs(anchor.bounding_box()["y"] - top) < 1
    assert page.evaluate("getSelection().toString()") == "讨论记录 31"
    page.evaluate("getSelection().removeAllRanges()")
    click("#open-settings-view")
    page.evaluate("message('后台补到的旧消息', 450)")
    click("#open-chat-view")
    expect(anchor).to_be_in_viewport()
    assert abs(anchor.bounding_box()["y"] - top) < 1
    click("#latest-message")
    expect(page.locator("#latest-message")).to_be_hidden()
    assert rectangles(page, controls) == before

    if narrow:
        click("#back-list")
    click("[data-panel=members]")
    target = page.locator("#member-list .contact")
    target.focus()
    box = target.bounding_box()
    page.mouse.move(box["x"] + 20, box["y"] + 12)
    page.mouse.down()
    page.evaluate("""() => {
      members.push({device_id:'aaa', online:true, nickname:'新成员'});
      members[0].nickname = '已更新的昵称';
      emit('member-changed',{});
    }""")
    expect(page.locator("#member-list .contact")).to_have_count(2)
    expect(target.first).to_be_focused()
    first = target.first.bounding_box()
    assert (box["x"], box["y"]) == (first["x"], first["y"])
    page.mouse.up()
    expect(page.locator("#peer-title")).to_contain_text("已更新的昵称")

    # A group message received in a direct chat marks the group without opening it.
    page.evaluate("message('群里有新消息', 5000)")
    expect(page.locator("#peer-title")).to_contain_text("已更新的昵称")
    expect(page.locator("[data-panel=groups]")).to_have_attribute("aria-label", "群组，有未读消息")
    if narrow:
        click("#back-list")
    click("[data-panel=files]")
    page.evaluate("""() => { window.progress = (id, index, status) => emit('transfer-progress',{
      file_id:id, file_name:'会议资料.pdf', chunk_index:index, chunk_count:2, direction:'incoming',
      from:'peer', total_size:100, status, path:status==='done'?'example.pdf':null
    }); progress('first',0,'running');progress('first',1,'done'); }""")
    save = page.locator("#transfers button:has-text('另存为')").first
    save.focus()
    save_box = save.bounding_box()
    page.evaluate("() => { progress('second',0,'running');progress('second',1,'done'); }")
    expect(save).to_be_focused()
    assert save.bounding_box() == save_box
    if narrow:
        click("#back-chat")
    click("#attach-file")
    page.fill("#file-path", "example.txt")
    send = page.locator("#send-file button[type=submit]")
    dialog_before = send.bounding_box()
    click("#pick-file")
    local_detail = page.locator("#file-dialog .dialog-feedback button")
    local_detail.focus()
    expect(local_detail).to_be_focused()
    page.evaluate("emit('desktop-error',{operation:'读取文件失败'.repeat(25),error:'test'})")
    assert dialog_before == send.bounding_box()
    expect(local_detail).to_be_focused()
    expect(page.locator("#file-dialog .dialog-feedback")).to_contain_text("选择文件失败")
    click("#close-file")
    click("#back-group")
    expect(field).to_have_value("还在写的草稿")
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    print(f"{width}px: stable controls, caret, history anchor, pointer target and dialog")


if __name__ == "__main__":
    with frontend() as url, sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="msedge", headless=True)
        for width, height in [(960, 640), (700, 520), (375, 667), (320, 480)]:
            page = browser.new_page(viewport={"width": width, "height": height}, locale="zh-CN")
            failures = []
            page.on("pageerror", lambda error: failures.append(str(error)))
            page.on("dialog", lambda dialog: (failures.append(dialog.message), dialog.dismiss()))
            page.add_init_script(BRIDGE)
            page.goto(url)
            exercise(page, width)
            if width == 960:
                exercise_recovery(page)
            assert not failures, failures
            page.close()
        page = browser.new_page()
        page.add_init_script(BRIDGE)
        page.goto(url)
        exercise_file_progress(page)
        page.reload()
        exercise_previews(page)
        browser.close()
