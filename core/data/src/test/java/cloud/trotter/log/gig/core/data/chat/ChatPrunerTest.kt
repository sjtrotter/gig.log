package cloud.trotter.log.gig.core.data.chat

import cloud.trotter.log.gig.core.database.chat.ChatDao
import cloud.trotter.log.gig.core.database.chat.ChatMessageEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class ChatPrunerTest {
    private val now = Instant.ofEpochMilli(1_800_000_000_000L)
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private class FakeChatDao(private val result: () -> Int) : ChatDao {
        val cutoffs = mutableListOf<Long>()
        override suspend fun insertMessage(message: ChatMessageEntity) = Unit
        override fun getMessagesForSession(dashId: String): Flow<List<ChatMessageEntity>> = emptyFlow()
        override fun getAllSessionIds(): Flow<List<String>> = emptyFlow()
        override suspend fun deleteOlderThan(cutoffMs: Long): Int {
            cutoffs += cutoffMs
            return result()
        }
    }

    @Test fun `the prune cuts at thirty days before the injected clock`() = runTest {
        val dao = FakeChatDao { 4 }

        assertEquals(4, ChatPruner(dao, clock).prune())

        assertEquals(listOf(now.toEpochMilli() - Duration.ofDays(30).toMillis()), dao.cutoffs)
    }

    @Test fun `a failed delete is reported as null and never thrown`() = runTest {
        val dao = FakeChatDao { throw IOException("disk") }

        assertNull(ChatPruner(dao, clock).prune())
        assertEquals(1, dao.cutoffs.size)
    }
}
