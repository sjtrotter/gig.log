package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1049: the load contract of a named parse field's `optional` flag. A JSON boolean only, a named field only, never a
 * field the branch's resolved shape requires; a violation isolates the rule (it does not load, the rest of the file
 * does).
 */
class ParseFieldOptionalityTest {

    private fun screenRules(json: String) =
        RuleCompiler.compileRules<UiNode>(Json.parseToJsonElement(json).jsonArray, RuleContext.SCREEN)

    private fun notificationRules(json: String) =
        RuleCompiler.compileRules<RawNotificationData>(Json.parseToJsonElement(json).jsonArray, RuleContext.NOTIFICATION)

    private fun idleRule(zoneSpec: String) = """[{"id":"test.screen.idle","priority":10,
        "parse":{"as":"idle","fields":{"zoneName":$zoneSpec}}}]"""

    @Test
    fun optionalParseFieldContract() {
        val find = """"find":{"hasIdSuffix":"zone"},"read":"text""""
        for (flag in listOf("true", "false")) {
            assertEquals(flag, 1, screenRules(idleRule("""{$find,"optional":$flag}""")).size)
        }
        for (flag in listOf("\"true\"", "null", "1", "{}", "[true]")) {
            assertEquals("a non-boolean optional $flag must not load", 0, screenRules(idleRule("""{$find,"optional":$flag}""")).size)
        }
    }

    @Test
    fun `a shape-required field cannot be optional, inherited or branch-local`() {
        val fields = """"payAmount":{"literal":10.5,"optional":true},"distance":{"literal":1.5}"""
        for (body in listOf(
            """"parse":{"as":"offer","fields":{$fields}}""",
            """"parse":{"as":"offer","fields":{$fields}},"branches":[{}]""",
            """"branches":[{"parse":{"as":"offer","fields":{$fields}}}]""",
            // The branch's own block has no `as`: it resolves the rule's shape, and the check reads that.
            """"parse":{"as":"offer","fields":{"payAmount":{"literal":1},"distance":{"literal":1}}},
               "branches":[{"parse":{"fields":{$fields}}}]""",
        )) {
            assertEquals(body, 0, screenRules("""[{"id":"test.screen.offer","priority":10,$body}]""").size)
        }
        val optionalTime = """"payAmount":{"literal":10.5},"distance":{"literal":1.5},
            "deliveryTimeText":{"find":{"hasText":"min"},"read":"text","optional":true}"""
        assertEquals(1, screenRules("""[{"id":"test.screen.offer","priority":10,"parse":{"as":"offer","fields":{$optionalTime}}}]""").size)
    }

    @Test
    fun `a sensitive rule that breaks the contract fails the file and names the field`() {
        val failure = try {
            screenRules("""[{"id":"test.sensitive.offer","priority":10,"parse":{"as":"offer","fields":{
                "payAmount":{"literal":10.5,"optional":true},"distance":{"literal":1.5}}}}]""")
            null
        } catch (e: RuleCompileException) {
            e
        }
        assertTrue(failure?.message, failure?.message?.contains("'payAmount'") == true)
    }

    @Test
    fun `notification fields follow the same contract`() {
        fun receipt(totalPay: String, storeName: String) = """[{"id":"test.notification.receipt","priority":10,
            "require":{"titleContains":"Order"},
            "parse":{"as":"post_task","fields":{"totalPay":$totalPay,"storeName":$storeName}}}]"""
        val text = """{"from":"text"}"""
        assertEquals(1, notificationRules(receipt(text, """{"from":"title","optional":true}""")).size)
        assertEquals(0, notificationRules(receipt("""{"from":"text","optional":true}""", """{"from":"title"}""")).size)
        assertEquals(0, notificationRules(receipt(text, """{"from":"title","optional":"yes"}""")).size)
    }

    @Test
    fun `optional sits on a named field, not a nested expression`() {
        val nestedInEach = """{"each":{"hasIdSuffix":"row"},"extract":{
            "label":{"find":{"hasIdSuffix":"label"},"read":"text","optional":true}}}"""
        val nestedInCoalesce = """{"coalesce":[{"find":{"hasIdSuffix":"a"},"read":"text","optional":true}]}"""
        for (spec in listOf(nestedInEach, nestedInCoalesce)) {
            assertEquals(spec, 0, screenRules(idleRule(spec)).size)
        }
    }

    @Test
    fun `the evidence set leaves out optional fields and keeps the rest`() {
        val branch = screenRules("""[{"id":"test.screen.idle","priority":10,"parse":{"as":"idle","fields":{
            "spotSaveDeadline":{"find":{"hasIdSuffix":"spot"},"read":"text","optional":true},
            "zoneName":{"find":{"hasIdSuffix":"zone"},"read":"text"},
            "isHeadingBackToZone":{"literal":false}}}}]""").single().branches.single()
        assertEquals(listOf("zoneName"), branch.parseEvidenceFields.keys.toList())
    }
}
