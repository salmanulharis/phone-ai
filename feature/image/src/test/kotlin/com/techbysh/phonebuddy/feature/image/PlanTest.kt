package com.techbysh.phonebuddy.feature.image

import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.feature.image.plan.EngineAbilities
import com.techbysh.phonebuddy.feature.image.plan.IntentPlan
import com.techbysh.phonebuddy.feature.image.plan.PlanAspect
import com.techbysh.phonebuddy.feature.image.plan.PlanParser
import com.techbysh.phonebuddy.feature.image.plan.PlanQuality
import com.techbysh.phonebuddy.feature.image.plan.PlanSpec
import com.techbysh.phonebuddy.feature.image.plan.PlanStyle
import com.techbysh.phonebuddy.feature.image.plan.RefineAction
import com.techbysh.phonebuddy.feature.image.plan.RefinePolicy
import com.techbysh.phonebuddy.feature.image.plan.RulePlanner
import com.techbysh.phonebuddy.feature.image.plan.Verdict
import com.techbysh.phonebuddy.feature.image.plan.normalized
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentPlanFormatTest {
    @Test fun schemaIsStrictModeShaped() {
        val s = Json.parseToJsonElement(IntentPlan.SCHEMA).jsonObject
        val props = s["properties"]!!.jsonObject.keys
        val required = s["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals("strict mode needs every property required", props, required)
        assertEquals("false", s["additionalProperties"]!!.jsonPrimitive.content)
    }

    @Test fun grammarCoversEveryEnumValueAndKey() {
        val g = IntentPlan.GRAMMAR
        (ImageMode.entries.map(IntentPlan::modeWire) + PlanStyle.entries.map { it.wire } + PlanAspect.entries.map { it.wire } + PlanQuality.entries.map { it.wire })
            .forEach { assertTrue("grammar lacks $it", g.contains("\"\\\"$it\\\"\"")) }
        Json.parseToJsonElement(IntentPlan.SCHEMA).jsonObject["properties"]!!.jsonObject.keys
            .forEach { assertTrue("grammar lacks key $it", g.contains("\\\"$it\\\":")) }
        assertTrue(g.lines().first().startsWith("root ::="))
        assertTrue("bounded constraint list", g.contains("{0,${IntentPlan.MAX_CONSTRAINTS - 1}}"))
    }
}

class PlanParserTest {
    private val good = """{"mode":"txt2img","subject":"cabin","style":"painting","aspect":"landscape","quality":"normal",
        "positive_prompt":"a cabin at night","negative":"","edit_instruction":null,"mask_target":null,"constraints":["a cabin","night"]}"""

    @Test fun strictWhenSchemaValid() {
        val p = PlanParser.parse(good)!!
        assertTrue(p.strict)
        assertEquals(PlanStyle.PAINTING, p.plan.style)
        assertEquals(listOf("a cabin", "night"), p.plan.constraints)
    }

    @Test fun repairsButFlagsSloppyOutput() {
        val p = PlanParser.parse("Sure! ```json\n{\"mode\":\"TXT2IMG\",\"style\":\"oil\",\"positive_prompt\":\"x\"}\n```")!!
        assertFalse(p.strict)
        assertEquals(ImageMode.TXT2IMG, p.plan.mode)
        assertEquals(PlanStyle.NONE, p.plan.style)
    }

    @Test fun capsConstraintsAndRejectsNonJson() {
        val many = good.replace("""["a cabin","night"]""", (1..9).joinToString(",", "[", "]") { "\"c$it\"" })
        assertEquals(IntentPlan.MAX_CONSTRAINTS, PlanParser.parse(many)!!.plan.constraints.size)
        assertNull(PlanParser.parse("no json here"))
        assertNull(PlanParser.parse("{broken"))
    }
}

class NormalizeTest {
    private val none = EngineAbilities(edit = false, textMask = false, upscale = false)
    private val all = EngineAbilities(edit = true, textMask = true, upscale = true)

    @Test fun noImageMeansTxt2img() {
        assertEquals(ImageMode.TXT2IMG, IntentPlan(mode = ImageMode.EDIT, positivePrompt = "x").normalized(false, false, all).mode)
    }

    @Test fun editWithoutEditEngineBecomesImg2img() {
        val p = IntentPlan(mode = ImageMode.EDIT, positivePrompt = "purple sky", editInstruction = "make the sky purple")
        assertEquals(ImageMode.IMG2IMG, p.normalized(true, false, none).mode)
        val kept = p.normalized(true, false, all)
        assertEquals(ImageMode.EDIT, kept.mode)
        assertEquals("make the sky purple", kept.editInstruction)
    }

    @Test fun textMaskOnlyWhenSupported() {
        val p = IntentPlan(mode = ImageMode.INPAINT, positivePrompt = "purple sky", maskTarget = "the sky")
        assertEquals(ImageMode.INPAINT, p.normalized(true, false, all).mode)
        assertEquals(ImageMode.IMG2IMG, p.normalized(true, false, none).mode)
        assertNull(p.normalized(true, false, none).maskTarget)
        // A painted mask wins over the text target.
        assertNull(p.normalized(true, true, all).maskTarget)
    }

    @Test fun txt2imgWithImageUsesIt() {
        assertEquals(ImageMode.IMG2IMG, IntentPlan(positivePrompt = "x").normalized(true, false, none).mode)
        assertEquals(ImageMode.INPAINT, IntentPlan(positivePrompt = "x").normalized(true, true, none).mode)
    }
}

class RulePlannerTest {
    @Test fun textRequest() {
        val p = RulePlanner.plan("Draw me a cozy cabin in snowy woods at night, watercolor, wide", hasImage = false, hasMask = false)
        assertEquals(ImageMode.TXT2IMG, p.mode)
        assertEquals(PlanStyle.PAINTING, p.style)
        assertEquals(PlanAspect.WIDE, p.aspect)
        assertFalse(p.positivePrompt.lowercase().startsWith("draw"))
        assertTrue(p.constraints.size in 2..IntentPlan.MAX_CONSTRAINTS)
    }

    @Test fun imageRequests() {
        assertEquals(ImageMode.UPSCALE, RulePlanner.plan("upscale this please", true, false).mode)
        assertEquals(ImageMode.OUTPAINT, RulePlanner.plan("extend the picture to the sides", true, false).mode)
        val sky = RulePlanner.plan("make the sky purple", true, false)
        assertEquals(ImageMode.INPAINT, sky.mode)
        assertEquals("the sky", sky.maskTarget)
        assertEquals(ImageMode.INPAINT, RulePlanner.plan("a red balloon", true, true).mode)
        assertEquals(ImageMode.IMG2IMG, RulePlanner.plan("in the style of van gogh", true, false).mode)
    }

    @Test fun qualityWords() {
        assertEquals(PlanQuality.DRAFT, RulePlanner.plan("quick draft of a fox", false, false).quality)
        assertEquals(PlanQuality.HIGH, RulePlanner.plan("highly detailed fox", false, false).quality)
    }
}

class PlanSpecTest {
    @Test fun sizesAreOnTheLatentGrid() {
        PlanAspect.entries.forEach { a ->
            val (w, h) = PlanSpec.size(a, 1024)
            assertEquals(0, w % 8); assertEquals(0, h % 8)
            assertEquals(1024, maxOf(w, h))
        }
        assertTrue(PlanSpec.size(PlanAspect.PORTRAIT, 1024).let { it.second > it.first })
    }

    @Test fun specIsValidAndCarriesEmphasis() {
        val plan = IntentPlan(positivePrompt = "a fox in snow", style = PlanStyle.PHOTO, quality = PlanQuality.DRAFT)
        val spec = PlanSpec.toJobSpec(plan, seed = 9, emphasis = listOf("two foxes"))
        assertNull(spec.validate())
        assertTrue(spec.prompt.startsWith("(two foxes:1.3)"))
        assertTrue(spec.prompt.contains("photograph"))
        assertEquals(768, maxOf(spec.width, spec.height))
        assertTrue(PlanSpec.prompt(plan, listOf("two foxes"), weightSyntax = false).startsWith("two foxes,"))
    }

    @Test fun editUsesInstruction() {
        val p = IntentPlan(mode = ImageMode.EDIT, positivePrompt = "a purple sky", editInstruction = "make the sky purple", style = PlanStyle.PHOTO)
        assertEquals("make the sky purple", PlanSpec.prompt(p))
    }

    @Test fun styleComesBeforeTheSentenceSoTruncationKeepsIt() {
        val p = IntentPlan(positivePrompt = "a fox in snow", style = PlanStyle.PAINTING)
        assertEquals("painting, visible brush strokes, a fox in snow", PlanSpec.prompt(p))
        assertEquals("two foxes, painting, visible brush strokes, a fox in snow", PlanSpec.prompt(p, listOf("two foxes"), weightSyntax = false))
    }

    @Test fun firstPlanIsDeterministicAndVariationsSample() {
        val first = ImagePlanner.sampling(0)
        assertEquals(0f, first.temperature)
        assertEquals(1, first.topK)
        val v1 = ImagePlanner.sampling(1)
        val v2 = ImagePlanner.sampling(2)
        assertTrue(v1.temperature > 0f && v1.topK > 1)
        assertTrue(v1.seed != v2.seed && v1.seed != first.seed)
        assertFalse(v1.thinking)
    }
}

class RefinePolicyTest {
    private val plan = IntentPlan(positivePrompt = "cabin, purple sky", maskTarget = "the sky", constraints = listOf("a cabin", "sky is purple"))

    @Test fun stopsWhenAllPassOrOutOfRounds() {
        assertEquals(RefineAction.Stop, RefinePolicy.next(plan, Verdict(plan.constraints, listOf(true, true)), 0, 2, true))
        assertEquals(RefineAction.Stop, RefinePolicy.next(plan, Verdict(plan.constraints, listOf(false, false)), 2, 2, true))
        assertEquals(RefineAction.Stop, RefinePolicy.next(plan, Verdict(plan.constraints, listOf(null, null)), 0, 2, true))
    }

    @Test fun localMissRepaintsRegionWhenPossible() {
        val v = Verdict(plan.constraints, listOf(true, false))
        assertEquals(RefineAction.RepaintRegion("the sky", listOf("sky is purple")), RefinePolicy.next(plan, v, 0, 2, canTextMask = true))
        assertEquals(RefineAction.Reseed(listOf("sky is purple")), RefinePolicy.next(plan, v, 0, 2, canTextMask = false))
    }

    @Test fun globalMissReseeds() {
        val v = Verdict(plan.constraints, listOf(false, false))
        assertEquals(RefineAction.Reseed(listOf("a cabin", "sky is purple")), RefinePolicy.next(plan, v, 1, 3, true))
    }

    @Test fun acceptsOnlyStrictImprovement() {
        val one = Verdict(plan.constraints, listOf(true, false))
        assertTrue(RefinePolicy.accept(null, one))
        assertFalse(RefinePolicy.accept(one, Verdict(plan.constraints, listOf(false, true))))
        assertTrue(RefinePolicy.accept(one, Verdict(plan.constraints, listOf(true, true))))
    }

    @Test fun mentionsMatchesWholeWords() {
        assertTrue(RefinePolicy.mentions("sky is purple", "the sky"))
        assertFalse(RefinePolicy.mentions("skyscraper", "the sky"))
    }
}

class ImageIntentAndVerifierTest {
    @Test fun detectsImageRequests() {
        assertEquals("a fox", ImageIntent.extract("/image a fox"))
        assertNotNull(ImageIntent.extract("Draw me a fox in the snow"))
        assertNotNull(ImageIntent.extract("generate an image of a lighthouse"))
        assertNotNull(ImageIntent.extract("please create a picture of two cats"))
        assertNotNull(ImageIntent.extract("paint me a sunset"))
    }

    @Test fun leavesOrdinaryChatAlone() {
        assertNull(ImageIntent.extract("how do I draw a fox?"))
        assertNull(ImageIntent.extract("make me a sandwich recipe"))
        assertNull(ImageIntent.extract("paint the fence white tips"))
        assertNull(ImageIntent.extract("can you create a python script"))
        assertNull(ImageIntent.extract("what is an image of a function"))
    }

    @Test fun parsesYesNo() {
        assertEquals(true, ImageVerifier.parseAnswer("""{"answer": "yes"}"""))
        assertEquals(false, ImageVerifier.parseAnswer("No, it is not."))
        assertNull(ImageVerifier.parseAnswer("I cannot tell"))
        assertEquals("box.ts.net", ImageVerifier.host("http://Box.ts.net:8188/"))
    }

    @Test fun verifierGrammarAndSchemaAgree() {
        val schema = Json.parseToJsonElement(ImageVerifier.FORMAT.schema).jsonObject
        assertEquals(listOf("yes", "no"), schema["properties"]!!.jsonObject["answer"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(ImageVerifier.FORMAT.grammar.startsWith("root ::="))
    }
}
