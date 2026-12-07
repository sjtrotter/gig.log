package cloud.trotter.log.gig.core.pipeline.rules

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The `optional` flag on a named parse field (#1049). `optional: true` declares a field that is legitimately empty
 * on some healthy frames of its screen (the dash pill showing the weekly goal instead of the dash total, a card that
 * is not drawn). Such a field stays out of `CompiledBranch.parseEvidenceFields`, so the #1036 total-rot trigger
 * ("every evidence field unresolved") never counts it. It is still extracted and still parsed into the output.
 *
 * The flag is a JSON boolean or the rule fails to load, and it sits only on a named field of a `parse.fields` block.
 * A field the branch's resolved shape requires (`ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE`) cannot be optional:
 * a null there is the partial-rot trigger, never a designed absence.
 */
internal object ParseFieldOptionality {

    const val KEY = "optional"

    /** One named field of a parse block: its expression without the flag, and whether it is optional. */
    class NamedField(val name: String, val expression: JsonElement, val optional: Boolean)

    /** Split every field of [fields] into its expression and its flag, checked against the resolved [shape]. */
    fun namedFields(fields: JsonObject, shape: String?, ruleId: String?): List<NamedField> {
        val named = fields.entries.map { (name, spec) -> split(name, spec, ruleId) }
        val required = shape?.let { ParsedFieldsFactory.REQUIRED_FIELDS_BY_SHAPE[it] }.orEmpty()
        val optionalRequired = named.filter { it.optional && it.name in required }.map { it.name }
        if (optionalRequired.isNotEmpty()) {
            throw RuleCompileException(
                "Rule '$ruleId' declares shape '$shape' but marks its required field(s) " +
                    "${optionalRequired.joinToString(", ") { "'$it'" }} optional",
                isolable = true,
            )
        }
        return named
    }

    private fun split(name: String, spec: JsonElement, ruleId: String?): NamedField {
        val obj = spec as? JsonObject
        val flag = obj?.get(KEY) ?: return NamedField(name, spec, optional = false)
        val value = (flag as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw RuleCompileException(
                "Rule '$ruleId': parse field '$name' has a non-boolean '$KEY' (use true or false)",
                isolable = true,
            )
        return NamedField(name, JsonObject(obj - KEY), value)
    }
}
