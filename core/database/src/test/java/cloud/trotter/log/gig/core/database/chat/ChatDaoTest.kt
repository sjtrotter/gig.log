package cloud.trotter.log.gig.core.database.chat

import androidx.room.Room
import cloud.trotter.log.gig.core.database.GigLogDatabase
import cloud.trotter.log.gig.core.database.chat.mappers.toDomain
import cloud.trotter.log.gig.core.database.chat.mappers.toEntity
import cloud.trotter.log.gig.domain.model.chat.ChatLineKind
import cloud.trotter.log.gig.domain.model.chat.ChatMessage
import cloud.trotter.log.gig.domain.model.chat.ChatPersona
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Duration

/** The chat retention prune against a real Room table under Robolectric (#1333). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatDaoTest {
    private lateinit var db: GigLogDatabase

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), GigLogDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun cleanup() { db.close() }

    private val now = 1_800_000_000_000L
    private fun daysAgo(days: Long) = now - Duration.ofDays(days).toMillis()
    private fun line(id: String, at: Long) = ChatMessageEntity(id, "dash", "line $id", at, "SYSTEM", "System")

    @Test fun `the prune deletes a 31-day-old line and keeps a 29-day-old one`() = runBlocking {
        val dao = db.chatDao()
        dao.insertMessage(line("old", daysAgo(31)))
        dao.insertMessage(line("recent", daysAgo(29)))
        dao.insertMessage(line("today", now))

        assertEquals(1, dao.deleteOlderThan(ChatRetention.cutoffMs(now)))

        assertEquals(listOf("recent", "today"), dao.getMessagesForSession("dash").first().map { it.id })
    }

    @Test fun `a line exactly 30 days old stays and goes one millisecond later`() = runBlocking {
        val dao = db.chatDao()
        dao.insertMessage(line("edge", daysAgo(30)))

        assertEquals(0, dao.deleteOlderThan(ChatRetention.cutoffMs(now)))
        assertEquals(listOf("edge"), dao.getMessagesForSession("dash").first().map { it.id })

        assertEquals(1, dao.deleteOlderThan(ChatRetention.cutoffMs(now + 1)))
        assertEquals(emptyList<String>(), dao.getMessagesForSession("dash").first().map { it.id })
    }

    @Test fun `the prune spans every dash and lines with no dash`() = runBlocking {
        val dao = db.chatDao()
        dao.insertMessage(ChatMessageEntity("a", "dash-a", "a", daysAgo(40), "SYSTEM", "System"))
        dao.insertMessage(ChatMessageEntity("b", null, "b", daysAgo(40), "SYSTEM", "System"))
        dao.insertMessage(ChatMessageEntity("c", "dash-a", "c", daysAgo(1), "SYSTEM", "System"))

        assertEquals(2, dao.deleteOlderThan(ChatRetention.cutoffMs(now)))
        assertEquals(listOf("dash-a"), dao.getAllSessionIds().first())
        assertEquals(listOf("c"), dao.getMessagesForSession("dash-a").first().map { it.id })
    }

    @Test fun `every line kind survives a save and read`() = runBlocking {
        val dao = db.chatDao()
        ChatLineKind.entries.forEach { kind ->
            dao.insertMessage(ChatMessage(kind.name, "dash", "line", now, ChatPersona.Dispatcher, kind).toEntity())
        }
        val read = dao.getMessagesForSession("dash").first().associate { it.id to it.toDomain().kind }
        assertEquals(ChatLineKind.entries.associateBy { it.name }, read)
    }

    @Test fun `an unknown stored kind reads as a note`() {
        assertEquals(ChatLineKind.NOTE, line("future", now).copy(kind = "FUTURE_KIND").toDomain().kind)
    }
}
