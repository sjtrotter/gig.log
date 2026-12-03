package cloud.trotter.log.gig.core.database.chat.mappers

import cloud.trotter.log.gig.core.database.chat.ChatMessageEntity
import cloud.trotter.log.gig.domain.model.chat.ChatLineKind
import cloud.trotter.log.gig.domain.model.chat.ChatMessage
import cloud.trotter.log.gig.domain.model.chat.ChatPersona

fun ChatMessageEntity.toDomain(): ChatMessage {
    // Persona parsing is the SSOT ChatPersona.fromWire (#audit-2); the name-bearing
    // personas (Merchant/Customer) carry personaName.
    val persona = ChatPersona.fromWire(this.personaType, name = this.personaName)

    return ChatMessage(
        id = this.id,
        dashId = this.dashId, // Mapped!
        text = this.text,
        timestamp = this.timestamp,
        persona = persona,
        // An unrecognized stored kind reads as NOTE: the log shows the line rather than lose it.
        kind = ChatLineKind.entries.firstOrNull { it.name == this.kind } ?: ChatLineKind.NOTE,
    )
}

fun ChatMessage.toEntity(): ChatMessageEntity {
    val type = when (this.persona) {
        is ChatPersona.Dispatcher -> "DISPATCHER"
        is ChatPersona.System -> "SYSTEM"
        is ChatPersona.Dasher -> "DASHER"
        is ChatPersona.Merchant -> "MERCHANT"
        is ChatPersona.Customer -> "CUSTOMER"
        is ChatPersona.Offer -> "OFFER"
        is ChatPersona.Navigator -> "NAVIGATOR"
        is ChatPersona.Dropoff -> "DROPOFF"
        is ChatPersona.Shopper -> "SHOPPER"
        is ChatPersona.Earnings -> "EARNINGS"
    }

    return ChatMessageEntity(
        id = this.id,
        dashId = this.dashId, // Mapped!
        text = this.text,
        timestamp = this.timestamp,
        personaType = type,
        personaName = this.persona.displayName,
        kind = this.kind.name,
    )
}
