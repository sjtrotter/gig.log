package cloud.trotter.log.gig.core.database

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** #1351: v28 → v29 adds `chat_messages.kind`; a line written before it reads as NOTE. */
@RunWith(AndroidJUnit4::class)
class ChatMigration28to29Test {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), GigLogDatabase::class.java,
        emptyList(), FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun anExistingChatLineBecomesANote() {
        val name = "migration-28-to-29"
        helper.createDatabase(name, 28).use { db ->
            db.execSQL("""INSERT INTO chat_messages (id, dashId, text, timestamp, personaType, personaName)
                VALUES ('line-1', 'dash', 'Shift paused', 1000, 'DISPATCHER', 'Dispatcher')""")
        }
        helper.runMigrationsAndValidate(name, 29, true).use { db ->
            db.query("SELECT kind, text, timestamp FROM chat_messages WHERE id = 'line-1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("NOTE", c.getString(0))
                assertEquals("Shift paused", c.getString(1))
                assertEquals(1000L, c.getLong(2))
            }
        }
    }
}
