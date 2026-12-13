package com.citius

import org.junit.Assert.*
import org.junit.Test

class CoachValidatorTest {
    /** The pack from plan section 11.3, reduced to what the tests need. */
    private fun pack() = CoachPack(
        v = 1, units = "mph, psi, ft, g, °F",
        car = CoachPack.Car("2001 Miata", "RWD", "manual", "200TW street"),
        session = CoachPack.Session("autocross", 6, "run 4"),
        setup_now = listOf(
            CoachPack.SetupItem("tp_f", "tire pressure front", "30 psi cold", "15-60 psi", "0.5 psi"),
            CoachPack.SetupItem("bar_f", "swaybar front", "position 2", "1-5 pos", "1 pos"),
            CoachPack.SetupItem("bar_r", "swaybar rear", "position 3", "1-5 pos", "1 pos")
        ),
        facts = listOf(
            CoachPack.Fact("F1", "run 6 total time vs run 4 (best)", "+0.62 s"),
            CoachPack.Fact("F2", "run 6 sector 3 time vs run 4", "+0.41 s"),
            CoachPack.Fact("F3", "run 6 sector 3: started slowing earlier than run 4 by", "30 ft"),
            CoachPack.Fact("F4", "run 6 sector 3 entry speed vs run 4", "-2.1 mph"),
            CoachPack.Fact("F5", "run 6 sector 3 peak braking vs run 4", "-0.12 g"),
            CoachPack.Fact("F6", "run 6 sector 5 coasting between slowing and accelerating", "0.6 s"),
            CoachPack.Fact("F7", "run 4 sector 5 coasting between slowing and accelerating", "0.2 s"),
            CoachPack.Fact("F8", "run 6 sector 2 exit: gear and rpm", "3rd at 2,900 rpm")
        ),
        cands = listOf(
            CoachPack.Candidate("C1", "DRIVING", where = "sector 3", tip = "brake later and harder",
                conf = "high", facts = listOf("F2", "F3", "F4", "F5")),
            CoachPack.Candidate("C2", "DRIVING", where = "sector 5",
                tip = "cut the coast: go from slowing straight to accelerating",
                conf = "medium", facts = listOf("F6", "F7")),
            CoachPack.Candidate("C4", "SETUP", adj = "bar_f",
                change = "swaybar front: position 2 -> 1", why = "mid-corner understeer",
                conf = "medium", facts = listOf("F1"))
        ),
        missing = listOf("No accelerator pedal data")
    )

    private fun validate(body: String, title: String = "Brake later into sector 3", c: String = "C1") =
        CoachValidator.validate(
            """{"summary":"Run 4 is still your best.","cards":[{"c":"$c","title":"$title","body":"$body"}]}""",
            pack(), 4)

    @Test fun planExamplePassesValidation() {
        val result = CoachValidator.validate("""
            {"summary": "Run 4 is still your best. Your biggest gains are braking into sector 3.",
             "cards": [
              {"c": "C1", "title": "Brake later into sector 3",
               "body": "In run 6 you started slowing {F3} earlier than run 4 and braked less firmly ({F5}), so you arrived {F4} slower. Use your run 4 braking point."},
              {"c": "C2", "title": "Cut the coast in sector 5",
               "body": "You coasted {F6} between slowing and accelerating, versus {F7} in run 4. Roll onto the throttle as you come off the brake."}
             ]}
        """.trimIndent(), pack(), 4)
        assertTrue(result.allErrors.joinToString("; "), result.fatalErrors.isEmpty())
        assertTrue(result.cards.all { it.valid })
        assertEquals(2, result.validCards.size)
        // Placeholders expand to display values.
        assertTrue(result.cards[0].body.contains("30 ft"))
        assertTrue(result.cards[0].body.contains("-0.12 g"))
    }

    @Test fun hallucinatedNumberIsRejected() {
        val result = validate("In run 6 you started slowing 25 ft earlier than run 4. Use the {F3} point.")
        assertTrue(result.cards.single().errors.any { it.contains("25") })
    }

    @Test fun factValuesPassVerbatim() {
        // "30" appears verbatim in F3's value, so writing it directly is tolerated;
        // the design prefers placeholders but does not forbid correct copying.
        val result = validate("In run 6 you started slowing {F3} earlier. Brake 30 ft later than now.")
        assertTrue(result.cards.single().errors.none { it.contains("30") })
    }

    @Test fun numberFromOtherCandidatesFactIsRejected() {
        // 0.6 is F6, which belongs to C2, not C1.
        val result = validate("You coasted {F6} in sector 3.", c = "C1")
        assertTrue(result.cards.single().errors.any { it.contains("F6") })
    }

    @Test fun bannedClaimsAreRejected() {
        assertTrue(validate("Brake pressure was too low.").cards.single().errors.any { it.contains("brake pressure") })
        assertTrue(validate("This will definitely make you faster.").cards.single().errors.any { it.contains("definitely") })
        assertTrue(validate("Turn the steering angle less.").cards.single().errors.any { it.contains("steering") })
    }

    @Test fun gearWordsNeedGearFacts() {
        assertTrue(validate("Downshift to 2nd before the corner.").cards.single().errors
            .any { it.contains("2nd") })
        // "3rd" appears in F8, but F8 is not on C1: still rejected.
        assertTrue(validate("You exit in 3rd.").cards.single().errors.any { it.contains("3rd") })
    }

    @Test fun setupCardMustNotNameOtherAdjustables() {
        val result = validate("Try the front swaybar softer and check your tire pressure front too.", c = "C4")
        assertTrue(result.cards.single().errors.any { it.contains("another adjustable") })
        val ok = validate("Understeer in slow corners. Try the swaybar front one step softer; the next runs will show.", c = "C4")
        assertTrue(ok.cards.single().errors.none { it.contains("another adjustable") })
    }

    @Test fun unknownAndDuplicateCandidatesAreRejected() {
        assertTrue(validate("text", c = "C9").cards.single().errors.any { it.contains("no such candidate") })
        val dup = CoachValidator.validate("""{"summary":"s","cards":[
            {"c":"C1","title":"t","body":"use {F3}"},
            {"c":"C1","title":"t","body":"use {F3} again"}]}""".replace("\n", ""), pack(), 4)
        assertTrue(dup.cards[1].errors.any { it.contains("more than once") })
    }

    @Test fun tooManyCardsIsFatal() {
        val cards = (1..5).joinToString(",") { """{"c":"C1","title":"t","body":"b {F3}"}""" }
        val result = CoachValidator.validate("""{"summary":"s","cards":[$cards]}""", pack(), 4)
        assertTrue(result.fatalErrors.any { it.contains("maxCards") })
    }

    @Test fun proseWrappedJsonIsTrimmedAndParsed() {
        val result = CoachValidator.validate(
            "Here is your report! ```json\n{\"summary\":\"s\",\"cards\":[{\"c\":\"C1\",\"title\":\"t\",\"body\":\"use {F3} now\"}]}\n``` hope it helps",
            pack(), 4)
        assertTrue(result.fatalErrors.isEmpty())
        assertTrue(result.cards.single().valid)
    }

    @Test fun invalidJsonIsFatal() {
        assertTrue(CoachValidator.validate("not json at all", pack(), 4).fatalErrors.isNotEmpty())
        assertTrue(CoachValidator.validate("{broken", pack(), 4).fatalErrors.isNotEmpty())
    }

    @Test fun overlongFieldsAreRejected() {
        val longBody = (1..90).joinToString(" ") { "word" }
        assertTrue(validate(longBody).cards.single().errors.any { it.contains("320") })
    }

    @Test fun sectorAndRunNumbersAreAllowed() {
        // "run 6", "run 4", "sector 3" exist in the pack facts.
        val result = validate("In run 6 sector 3 you were behind run 4. Use {F3} as your marker.")
        assertTrue(result.cards.single().errors.none { it.contains("not in its facts") })
    }
}
