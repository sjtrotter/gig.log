package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.pipeline.StateMachineContract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * #1322: the editor schema's two click `intent` enums are hand-maintained copies of
 * [StateMachineContract.CLICK_INTENTS] so an editor flags an unlisted intent as it is typed; this pin is the one
 * place they can drift loudly (principle 5).
 */
class ClickIntentSchemaEnumPinTest {

    @Test
    fun `the click rule and click branch intent enums match the contract without duplicates`() {
        val defs = Json.parseToJsonElement(File(repoRoot, "docs/rules.schema.json").readText()).jsonObject
            .getValue("\$defs").jsonObject
        for (def in listOf("clickRule", "clickBranchObject")) {
            val wires = defs.getValue(def).jsonObject
                .getValue("properties").jsonObject
                .getValue("intent").jsonObject
                .getValue("enum").jsonArray
                .map { it.jsonPrimitive.content }
            assertEquals("$def intent enum vs StateMachineContract.CLICK_INTENTS", StateMachineContract.CLICK_INTENTS, wires.toSet())
            assertEquals("$def intent enum must not contain duplicates", wires.toSet().size, wires.size)
        }
    }

    private val repoRoot: File by lazy {
        var dir = File(".").absoluteFile.normalize()
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile ?: error("could not locate the repo root")
        dir
    }
}
