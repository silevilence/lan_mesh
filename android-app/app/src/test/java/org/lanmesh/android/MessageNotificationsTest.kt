package org.lanmesh.android

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class MessageNotificationsTest {
    private val peer = UUID.randomUUID()
    private val config = GroupConfig(UUID.randomUUID(), UUID.randomUUID(), "", "项目组", "本机")
    private val group = GroupView(config, groupAvatar = "group-photo",
        members = listOf(Member(peer, "小李", true, "person-photo")),
        messages = listOf(
            ChatEntry(UUID.randomUUID(), null, false, "小李", "第一条"),
            ChatEntry(UUID.randomUUID(), peer, false, "小李", "secret/path/进度.txt", file = true),
            ChatEntry(UUID.randomUUID(), null, false, "小周", "明天\n  见"),
            ChatEntry(UUID.randomUUID(), peer, true, "本机", "我的回复")
        ), unread = mapOf(null to 2, peer to 1))

    @Test fun selectsLatestIncomingPerConversation() {
        assertEquals(MessagePreview("项目组", "小周：明天 见", "group-photo", 2), group.messagePreview(null, false))
        assertEquals(MessagePreview("小李", "[文件] 进度.txt", "person-photo", 1), group.messagePreview(peer, false))
        assertNull(group.messagePreview(UUID.randomUUID(), false))
        assertNull(group.copy(unread = emptyMap()).messagePreview(null, false))
    }

    @Test fun privatePreviewOmitsSenderTextAndFileNames() {
        assertEquals("2 条未读消息", group.messagePreview(null, true)?.body)
        assertEquals("1 条未读消息", group.messagePreview(peer, true)?.body)
    }

    @Test fun distinctGroupsAndPeersCannotReplaceEachOthersNotifications() {
        val groupId = config.groupId
        val keys = listOf(Conversation(groupId, null), Conversation(groupId, peer),
            Conversation(UUID.randomUUID(), peer), Conversation(groupId, UUID.randomUUID()))
        assertEquals(4, keys.map { it.tag }.toSet().size)
        assertEquals(keys[1].tag, Conversation(groupId, peer).tag)
    }
}
