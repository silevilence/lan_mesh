"""Run after prepare-dist.ps1. Exercise both pages without using the desktop."""
from base64 import b64encode
from pathlib import Path

from playwright.sync_api import expect, sync_playwright
from test_chat_stability import BRIDGE, frontend


def exercise(browser, url):
    main = browser.new_page(locale="zh-CN")
    main.add_init_script(BRIDGE + """
      window.tray = () => calls.filter(([name]) => name === 'set_tray_unread').at(-1)?.[1];
      window.dm = () => emit('message-received', {group_id:'b', message:{type:'text',
        header:{source_device_id:'peer', target:{kind:'device', device_id:'self'}},
        payload:{sender_nickname:'同事', content:'稍后发给你'}}});
    """)
    main.goto(url)
    main.click("#session-list .contact")
    main.evaluate("message('已在阅读', 5)")
    main.wait_for_function("tray()?.rows.length === 0")
    main.fill("#message-input", "保留草稿")
    icons = Path(__file__).resolve().parents[1] / "src-tauri/icons"
    group_avatar, member_avatar = [
        b64encode((icons / name).read_bytes()).decode() for name in ("32x32.png", "64x64.png")
    ]
    main.evaluate("""([groupAvatar, memberAvatar]) => {
      group.settings = {avatar:groupAvatar};
      members[0].avatar = memberAvatar;
      saved.push({...group, group_id:'b', group_name:'技术交流'});
      emit('groups-changed', {});
      Object.defineProperty(document, 'hasFocus', {configurable:true, value:()=>false});
      message("第一条", 10);
      message("第二条", 20);
      emit('message-received', {group_id:'b', message:{type:'text',
        header:{source_device_id:'other'}, payload:{sender_nickname:'小周',content:'<b>会议室</b>见'}}});
      dm();
    }""", [group_avatar, member_avatar])
    main.wait_for_function("tray().rows.length === 3 && tray().rows[0].avatar")
    rows = main.evaluate("tray().rows")
    assert rows[0]["avatar"] == member_avatar and rows[0]["deviceId"] == "peer"
    assert rows[1]["avatar"] == group_avatar and rows[1]["summary"] == "小周：<b>会议室</b>见"
    assert rows[2]["avatar"] == group_avatar and rows[2]["count"] == 2
    assert rows[2]["summary"] == "同事：第二条"
    assert len(main.evaluate("tray().icon")) == 4096

    popup = browser.new_page(viewport={"width": 336, "height": 258}, color_scheme="dark")
    popup.add_init_script("""window.__TAURI__ = {core:{Channel:class {}, invoke:async (name, args) => {
      if (name === "subscribe_tray_preview") window.render = args.updates.onmessage;
      if (name === "tray_action") window.action = args.payload;
    }}}""")
    popup.goto(url + "/src/tray.html")
    popup.set_viewport_size({"width": 336, "height": 390})
    popup.evaluate("""() => render(Array.from({length:8}, (_,i) => ({
      title:"很长的群名称".repeat(10), summary:"消息".repeat(80), count:100+i
    })))""")
    expect(popup.locator(".unread-count").last).to_have_text("99+")
    assert popup.locator("main").evaluate("el => el.scrollHeight > el.clientHeight && el.scrollWidth === el.clientWidth")
    popup.locator(".unread-row").last.scroll_into_view_if_needed()
    expect(popup.locator("footer")).to_be_in_viewport()
    popup.set_viewport_size({"width": 336, "height": 258})
    popup.evaluate("rows => render(rows)", rows)
    expect(popup.locator(".unread-row")).to_have_count(3)
    expect(popup.locator(".unread-row b")).to_have_count(0)
    assert popup.evaluate("document.querySelector('main').scrollHeight === document.querySelector('main').clientHeight")
    popup.click(".unread-row:first-child")
    main.evaluate("target => { delete document.hasFocus; emit('tray-action', target); }", popup.evaluate("action"))
    expect(main.locator("#peer-title")).to_contain_text("单聊 同事")
    main.wait_for_function("tray().rows.length === 2")
    assert [row["groupId"] for row in main.evaluate("tray().rows")] == ["b", "g"]
    assert main.evaluate("tray().rows[0].deviceId === null && tray().rows[0].avatar === group.settings.avatar")

    popup.click("#all")
    main.evaluate("target => emit('tray-action', target)", popup.evaluate("action"))
    expect(main.locator("#unread-dialog .unread-row")).to_have_count(2)
    main.click("#unread-list .unread-row:last-child")
    expect(main.locator("#message-input")).to_have_value("保留草稿")
    main.wait_for_function("tray().rows.length === 1")
    popup.evaluate("rows => render(rows)", main.evaluate("tray().rows"))
    popup.click("#ignore")
    main.evaluate("target => emit('tray-action', target)", popup.evaluate("action"))
    main.wait_for_function("tray().rows.length === 0 && !tray().icon.length")
    expect(main.locator("#session-list .unread")).to_have_count(1)
    main.evaluate("""emit('transfer-progress', {group_id:'b', file_id:'a', file_name:'计划.pdf',
      from:'peer', direction:'incoming', status:'done', chunk_count:1, chunk_index:0,
      total_size:10, path:'cache/计划.pdf'})""")
    main.wait_for_function("tray().rows.length === 1")
    row = main.evaluate("tray().rows[0]")
    assert row["summary"] == "同事：[文件] 计划.pdf" and row["count"] == 2
    main.click("#open-settings-view")
    main.uncheck("#tray-preview")
    main.click("#save-settings")
    main.wait_for_function("tray().rows.length === 0")
    assert main.evaluate("JSON.parse(localStorage.lanMeshSettings).notificationsEnabled")
    popup.close()
    main.close()
    print("Tray avatars, read state, DM navigation, previews, ignore, new file and settings passed")


if __name__ == "__main__":
    with frontend() as url, sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="msedge", headless=True)
        exercise(browser, url)
        browser.close()
