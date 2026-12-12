package cloud.trotter.log.gig.core.database.chat

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "chat_messages",
    indices = [Index("dashId")]
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    val dashId: String?,
    val text: String,
    val timestamp: Long,
    val personaType: String,
    val personaName: String,
    /** The `ChatLineKind` name the producer set; rows written before v29 read as NOTE. */
    @ColumnInfo(defaultValue = "'NOTE'") val kind: String = "NOTE",
)
