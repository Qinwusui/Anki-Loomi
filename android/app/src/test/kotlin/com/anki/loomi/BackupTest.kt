package com.anki.loomi

import com.anki.loomi.model.*
import com.anki.loomi.sync.*
import java.io.ByteArrayInputStream
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** 文件边界、跨身份隔离和来源白名单。 */
class BackupTest {
    private val who = Membership("me", Couple("pair", status = "active"))
    private val password = messageKey().toCharArray()
    private val task = TodoItem("draft", "me", 0, Todo("only-in-payload"))
    private val file = BackupFile("me", "pair", setOf(Part.Tasks), tasks = listOf(task))

    @Test fun authenticatedAndBoundToPair(): Unit {
        val bytes = file.seal(password)
        assertFalse(bytes.decodeToString().contains(task.task.title))
        assertEquals(file, openBackup(bytes.inputStream(), password, who))
        assertThrows(Exception::class.java) { openBackup(bytes.inputStream(), messageKey().toCharArray(), who) }
        bytes[bytes.lastIndex]++
        assertThrows(Exception::class.java) { openBackup(bytes.inputStream(), password, who) }
        assertThrows(Exception::class.java) { openBackup(ByteArrayInputStream(bytes, 0, 40), password, who) }
        assertThrows(Exception::class.java) { file.seal(charArrayOf('x')) }
        assertThrows(Exception::class.java) { file.checked(who.copy(uid = "other")) }
        assertThrows(Exception::class.java) { file.checked(who.copy(pair = who.pair.copy(id = "next"))) }
        assertThrows(Exception::class.java) { file.checked(who.copy(pair = who.pair.copy(status = "cooling_off"))) }
    }

    @Test fun limitsAndPrivateFields(): Unit {
        assertFalse(Part.Memory in defaultParts)
        assertFalse(Part.Media in defaultParts)
        for (bad in listOf(
            file.copy(version = 2), file.copy(tasks = List(4001) { task.copy(id = "a$it") }),
            file.copy(tasks = listOf(task, task)), file.copy(tasks = listOf(task.copy(order = "pending"))),
            file.copy(tasks = listOf(task.copy(assignee = "me"))), file.copy(tasks = listOf(task.copy(revision = 3))),
            file.copy(tasks = listOf(task.copy(owner = "other"))), file.copy(parts = setOf(Part.Home)),
            file.copy(photos = mapOf("draft" to "not-a-jpeg")),
            file.copy(parts = setOf(Part.Tasks, Part.Travel), travel = listOf(TravelStop("id", "trip",
                TravelKind.Stay, 10, 12, "UTC", links = setOf(TravelRef(TravelSource.Album, "id"))))),
        )) assertThrows(Exception::class.java) { bad.checked(who) }
        assertThrows(Exception::class.java) { openBackup(ByteArray(9_000_000).inputStream(), password, who) }
        assertThrows(Exception::class.java) { checkSpace(0, 1) }
        assertThrows(Exception::class.java) {
            decodeBackup(Json.encodeToString(file).replaceFirst("{", "{\"session\":\"other\","), who)
        }
    }

    @Test fun localDraftRulesAndGates(): Unit {
        val private = TodoStore(listOf(task, task.copy(id = "busy"), task.copy(id = "linked"),
            task.copy(id = "remote", revision = 1), task.copy(id = "order", order = "held")),
            publishing = setOf("busy"))
        assertEquals(listOf(task), private.exportTasks(who.uid, setOf("linked")))
        val lock = LockSession(LockOptions(ledger = true, album = true))
        assertEquals(LockArea.Ledger, lock.missing(backupAreas(setOf(Part.Ledger))))
        assertEquals(LockArea.Album, lock.missing(backupAreas(setOf(Part.Media))))
        assertNull(lock.missing(backupAreas(setOf(Part.Tasks))))
    }
}
