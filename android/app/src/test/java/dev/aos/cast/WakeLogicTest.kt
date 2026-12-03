package dev.aos.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class WakeLogicTest {
  @Test fun wakeOnlyAtTheStart() {
    assertEquals(1, WakeLogic.wakeWords("friday", "friday"))
    assertEquals(2, WakeLogic.wakeWords("hey friday [unk]", "friday"))
    assertEquals(2, WakeLogic.wakeWords("okay friday", "friday"))
    assertNull(WakeLogic.wakeWords("[unk] friday", "friday")) // "the meeting is on Friday"
    assertNull(WakeLogic.wakeWords("", "friday"))
    assertNull(WakeLogic.wakeWords("[unk] okay friday [unk]", "friday"))
  }

  @Test fun commandAfterTheWakeWord() {
    assertEquals("are you here", WakeLogic.command("why are you here", 1)) // the small model hears "why"
    assertEquals("are you here", WakeLogic.command("friday are you here", 1))
    assertEquals("what's on my agenda", WakeLogic.command("hey friday what's on my agenda", 2))
    assertEquals("plan my week", WakeLogic.command("fry day plan my week", 1))
    assertEquals("", WakeLogic.command("friday", 1))
    assertEquals("", WakeLogic.command("", 1))
    assertEquals("are you there", WakeLogic.command("frightened are you there", 1)) // unknown spelling: drop wake words
  }

  @Test fun addressedByTranscript() {
    assertEquals(true, WakeLogic.addressed("Friday, are you here?", "friday"))
    assertEquals(true, WakeLogic.addressed("Hey Friday what's on", "friday"))
    assertEquals(true, WakeLogic.addressed("Okay, fry day, plan my week", "friday"))
    assertEquals(false, WakeLogic.addressed("And finally, with only minutes to spare", "friday"))
    assertEquals(false, WakeLogic.addressed("We meet every week on Friday", "friday"))
  }

  @Test fun wantsOutOnlyForAWholeGoodbye() {
    assertTrue(WakeLogic.wantsOut("Bye.", "friday"))
    assertTrue(WakeLogic.wantsOut("okay Friday, cancel", "friday"))
    assertTrue(WakeLogic.wantsOut("band karo", "friday"))
    assertFalse(WakeLogic.wantsOut("stop the timer", "friday"))
    assertFalse(WakeLogic.wantsOut("Friday", "friday"))
  }

  @Test fun saidYesNeedsAClearYes() {
    assertTrue(WakeLogic.saidYes("haan kar do"))
    assertTrue(WakeLogic.saidYes("Yes, call."))
    assertFalse(WakeLogic.saidYes("no wait"))
    assertFalse(WakeLogic.saidYes("who is that"))
    assertFalse(WakeLogic.saidYes(""))
  }

  @Test fun spotsEachCastName() {
    assertEquals("operator" to 1, WakeLogic.spot("friday"))
    assertEquals("heart" to 3, WakeLogic.spot("hey star ha"))
    assertEquals("keeper" to 1, WakeLogic.spot("egress"))
    assertNull(WakeLogic.spot("[unk] friday"))
    assertEquals("heart", WakeLogic.spotPartial("stair ha"))
    assertTrue(WakeLogic.addressedTo("Stareha, how are you", "heart"))
    assertTrue(WakeLogic.addressedTo("Igres check the backups", "keeper"))
    assertFalse(WakeLogic.addressedTo("what is for dinner", "keeper"))
  }

  @Test fun lateRequestIsNotAYes() {
    val asked = setOf("mom", "call", "friday")
    assertEquals("", WakeLogic.answerWords("Okay Friday, call mom.", asked))
    assertFalse(WakeLogic.saidYes(WakeLogic.answerWords("Okay Friday, call mom.", asked)))
    assertTrue(WakeLogic.saidYes(WakeLogic.answerWords("Okay Friday, call mom. Haan.", asked)))
    assertTrue(WakeLogic.saidYes(WakeLogic.answerWords("yes", asked)))
    assertFalse(WakeLogic.saidYes(WakeLogic.answerWords("no wait", asked)))
  }

  @Test fun onlyAShortClearYesCounts() {
    val asked = setOf("mom", "call", "friday")
    assertTrue(WakeLogic.clearYes("Haan.", asked))
    assertTrue(WakeLogic.clearYes("yes call her", asked))
    assertFalse(WakeLogic.clearYes("", asked))
    assertFalse(WakeLogic.clearYes("Okay Friday, call mom.", asked))
    assertFalse(WakeLogic.clearYes("play YouTube", asked))
    assertFalse(WakeLogic.clearYes("no, who told you to call mom", asked))
    assertFalse(WakeLogic.clearYes("okay so what is happening with the runner today", asked))
  }
}
