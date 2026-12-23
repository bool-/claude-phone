package lol.fucking.phone.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which MCP tools wait for a yes, decided by name alone (the server's own labels don't count). */
class McpAskFirstTest {
    private fun asks(verb: String, vararg names: String) =
        names.forEach { assertEquals(it, verb, McpPhoneTool.askFirstVerb(it)) }

    private fun runs(vararg names: String) = names.forEach { assertNull(it, McpPhoneTool.askFirstVerb(it)) }

    @Test
    fun deletingAsksHoweverTheNameIsWritten() {
        asks("delete", "delete-task", "delete_task", "deleteTask", "DeleteTask", "DELETE_TASK", "bulkDeleteTasks", "todo.delete_task", "HTTPDelete", "delete2")
        asks("remove", "removeLabel", "remove-collaborator")
        asks("clear", "clearCompleted")
    }

    @Test
    fun sendingAndPayingAsk() {
        asks("send", "send_email", "sendMessage", "gmail_send_draft")
        asks("post", "postUpdate", "slack_post_message", "create_post")
        asks("message", "create_message", "messageUser")
        asks("email", "email_invoice")
        asks("share", "shareFile")
        asks("invite", "invite_user")
        asks("pay", "payInvoice")
        asks("transfer", "transfer_funds")
        asks("publish", "publishPage")
    }

    @Test
    fun readingAndOrdinaryEditsRunDirectly() {
        runs(
            "get_message", "listMessages", "read_email", "search-email", "getPost", "mark_message_read", "find-tasks",
            "complete-tasks", "reschedule-tasks", "add-tasks", "update-tasks", "create_event", "get_deleted_items",
            "payload_info", "sender_info", "list_payments",
        )
    }
}
