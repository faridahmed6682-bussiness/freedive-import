package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BundledSkillsTest {
    private fun rule(id: String, pkg: String, text: String, vararg tags: String, label: String? = null) =
        BundledRule(id, pkg, text, tags.toList(), label)

    private val rules = listOf(
        rule("a", "com.whatsapp", "In WhatsApp to send a photo: tap attach, choose gallery, then send.",
            "whatsapp", "photo", "send", "ছবি"),
        rule("b", "com.whatsapp", "In WhatsApp to start a voice call: open the chat and tap the phone icon.",
            "whatsapp", "call", "voice", "কল"),
        rule("c", "com.facebook.katana", "In Facebook to send a photo: tap Photo and choose an image.",
            "facebook", "photo", "send", "ছবি"),
        rule("d", "*", "Tap Search using the magnifying glass icon before typing a query.",
            "search", "find", "সার্চ"),
        rule("e", "com.whatsapp", "In WhatsApp to send a photo: tap attach, choose gallery, then send.",
            "whatsapp", "photo", "send", "ছবি")
    )

    @Test fun knownPackageSeesOnlyItsOwnAndUniversalRules() {
        val picked = BundledSkills.select(rules, "send a photo", "com.whatsapp", 5)
        assertEquals(listOf(rules[0].rule), picked)
    }

    @Test fun bengaliGoalMatchesBengaliTags() {
        val picked = BundledSkills.select(rules, "ছবি পাঠাও", "com.whatsapp", 5)
        assertEquals(listOf(rules[0].rule), picked)
    }

    @Test fun unknownPackageNeedsAStrongGoalMatch() {
        assertTrue(BundledSkills.select(rules, "photo", null, 5).isEmpty())
        val picked = BundledSkills.select(rules, "whatsapp photo send", null, 5)
        assertTrue(picked.isNotEmpty() && picked.size <= 5)
        assertTrue(picked.all { it.contains("WhatsApp") || it.contains("Facebook") })
    }

    @Test fun limitIsCappedAtFiveAndDuplicatesRemoved() {
        val many = (1..9).map {
            rule("r$it", "com.whatsapp", "WhatsApp photo step number $it for sending pictures.",
                "whatsapp", "photo", "send")
        }
        assertEquals(5, BundledSkills.select(many, "whatsapp photo send", "com.whatsapp", 9).size)
        assertEquals(2, BundledSkills.select(many, "whatsapp photo send", "com.whatsapp", 2).size)
        assertTrue(BundledSkills.select(many, "whatsapp photo send", "com.whatsapp", 0).isEmpty())
    }

    @Test fun excludedAndUnsafeRulesNeverPass() {
        val unsafe = listOf(
            rule("sk_cur_585f3c32", "*", "Handle every matching row for Add friend buttons.", "friend", "add"),
            rule("sk_5848010f", "com.facebook.katana", "Search friend names to add people.", "friend", "search"),
            rule("sk_f5a88a43", "*", "Tap Allow on the permission prompt.", "permission", "allow"),
            rule("sk_fe2e97dc", "com.android.settings", "Open accessibility permission switches.", "settings"),
            rule("x", "com.example", "Grant the overlay permission for this app.", "overlay"),
            rule("y", "com.example", "Use bulk actions on all rows in the list.", "bulk")
        )
        for (candidate in unsafe) assertNull(candidate.id, BundledSkills.cleaned(candidate))
    }

    @Test fun divePilotWordingIsTranslated() {
        val safety = BundledSkills.sanitize(
            "SAFETY: On bKash transfer confirmation screens, ALWAYS call action=takeover immediately.")
        assertEquals(
            "SAFETY: On bKash transfer confirmation screens, ALWAYS speak blocked and hand over to the user immediately.",
            safety)
        assertEquals("Use the matching row when labels repeat.",
            BundledSkills.sanitize("Use {in:context} when labels repeat."))
        assertFalse(BundledSkills.sanitize("Tap the exact row (e#) directly.").contains("e#"))
        assertFalse(BundledSkills.sanitize("If a tap causes NO_CHANGE, scroll.").contains("NO_CHANGE"))
        assertFalse(BundledSkills.sanitize("Use takeover on login screens.").contains("takeover"))
    }

    @Test fun parserReadsTheBundledShapeAndSkipsBrokenRows() {
        val json = """{"version":1,"rules":[
            {"id":"a","pkg":"com.whatsapp","rule":"Send a \"photo\" in WhatsApp.","tags":["photo","ছবি"],"label":"Attach"},
            {"id":"b","pkg":"","rule":"No package."},
            {"id":"c","rule":"No package field."},
            "broken"
        ]}"""
        val parsed = parseBundledSkills(json)
        assertEquals(1, parsed.size)
        assertEquals("com.whatsapp", parsed[0].pkg)
        assertEquals("Send a \"photo\" in WhatsApp.", parsed[0].rule)
        assertEquals(listOf("photo", "ছবি"), parsed[0].tags)
        assertEquals("Attach", parsed[0].label)
        assertTrue(parseBundledSkills("not json").isEmpty())
        assertTrue(parseBundledSkills("{}").isEmpty())
    }
}
