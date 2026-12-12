package cloud.trotter.log.gig.domain.model.chat

// The pristine business object.
data class ChatMessage(
    val id: String,
    val dashId: String?,
    val text: String,
    val timestamp: Long,
    val persona: ChatPersona,
    val kind: ChatLineKind = ChatLineKind.NOTE,
)
