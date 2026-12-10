package com.mahadi.claudesessions.ui

import com.google.gson.JsonParser
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextField
import com.mahadi.claudesessions.AskedOption
import com.mahadi.claudesessions.AskedQuestion
import com.mahadi.claudesessions.PermissionRequest
import com.mahadi.claudesessions.TranscriptFixtures
import com.mahadi.claudesessions.askedQuestionsOf
import java.awt.Component
import java.awt.Container
import java.nio.file.Files
import javax.swing.JPanel

/** Claude's multiple-choice questions as a picker: what you can pick, when Send wakes up, and what is sent back. */
class QuestionCardTest : BasePlatformTestCase() {

    private val dateQuestion = AskedQuestion(
        question = "The Royalty tab picks a month, but the Projects picker picks a day. How should the Royalty tab use it?",
        header = "Date picker",
        multiSelect = false,
        options = listOf(
            AskedOption(
                "Projects calendar, month taken from the day (Recommended)",
                "Same field and day calendar as tasks (27/11/2026). Pick any day and the report is for that day's month, shown under the field as \"November 2026\".",
            ),
            AskedOption("Same look, but still month only", "Keep choosing a whole month, but dress the field like the Projects picker."),
        ),
    )
    private val partsQuestion = AskedQuestion(
        question = "Which places should get it?",
        header = "Places",
        multiSelect = true,
        options = listOf(AskedOption("Royalty tab", null), AskedOption("Terms dialog", "New rate from a month")),
    )

    private fun <T : Component> all(root: Component, type: Class<T>): List<T> {
        val found = ArrayList<T>()
        fun walk(component: Component) {
            if (type.isInstance(component)) found.add(type.cast(component))
            if (component is Container) component.components.forEach(::walk)
        }
        walk(root)
        return found
    }

    private fun click(chip: ActionChip) {
        chip.setSize(chip.preferredSize)
        val press = java.awt.event.MouseEvent(chip, java.awt.event.MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, 4, 4, 1, false, java.awt.event.MouseEvent.BUTTON1)
        val release = java.awt.event.MouseEvent(chip, java.awt.event.MouseEvent.MOUSE_RELEASED, System.currentTimeMillis(), 0, 4, 4, 1, false, java.awt.event.MouseEvent.BUTTON1)
        chip.mouseListeners.forEach { it.mousePressed(press) }
        chip.mouseListeners.forEach { it.mouseReleased(release) }
    }

    private class Outcome {
        var answers: Map<String, String>? = null
        var skipped = false
    }

    private fun cardFor(vararg questions: AskedQuestion, outcome: Outcome = Outcome()): QuestionCard =
        QuestionCard(questions.toList(), onAnswer = { outcome.answers = it }, onSkip = { outcome.skipped = true })

    fun testSendWakesUpOnlyOnceTheQuestionHasAnAnswer() {
        val outcome = Outcome()
        val card = cardFor(dateQuestion, outcome = outcome)
        val (send, skip) = all(card, ActionChip::class.java)

        assertFalse("nothing chosen yet", send.isEnabled)
        click(send)
        assertNull("a click on a quiet Send does nothing", outcome.answers)

        card.choiceRows[1].press()
        assertTrue(send.isEnabled)
        click(send)
        assertEquals(mapOf(dateQuestion.question to "Same look, but still month only"), outcome.answers)
        assertTrue(skip.isEnabled)
    }

    fun testASingleChoiceKeepsOnlyTheLastPick() {
        val card = cardFor(dateQuestion)

        card.choiceRows[0].press()
        card.choiceRows[1].press()

        assertEquals(listOf(false, true, false), card.choiceRows.map { it.selected })
        assertEquals("Same look, but still month only", card.answers()!!.values.single())
    }

    fun testAMultipleChoiceCanKeepSeveralAndTakeOneBack() {
        val card = cardFor(partsQuestion)

        card.choiceRows[0].press()
        card.choiceRows[1].press()
        assertEquals("Royalty tab, Terms dialog", card.answers()!!.values.single())

        card.choiceRows[0].press()
        assertEquals("Terms dialog", card.answers()!!.values.single())

        card.choiceRows[1].press()
        assertNull("everything taken back is no answer", card.answers())
    }

    fun testOtherNeedsWordsAndSendsThem() {
        val card = cardFor(dateQuestion)
        val field = all(card, JBTextField::class.java).single()

        card.choiceRows.last().press()
        assertNull("Other with nothing typed is not an answer", card.answers())

        field.text = "  Use the month picker from Reports  "
        assertEquals("Use the month picker from Reports", card.answers()!!.values.single())
    }

    fun testEveryQuestionNeedsItsOwnAnswer() {
        val card = cardFor(dateQuestion, partsQuestion)
        val send = all(card, ActionChip::class.java).first()

        card.choiceRows[0].press()
        assertFalse("one of two answered", send.isEnabled)

        card.choiceRows[3].press()
        assertTrue(send.isEnabled)
        assertEquals(
            mapOf(dateQuestion.question to dateQuestion.options[0].label, partsQuestion.question to "Royalty tab"),
            card.answers(),
        )
    }

    fun testSkipReportsThatNothingWasAnswered() {
        val outcome = Outcome()
        val card = cardFor(dateQuestion, outcome = outcome)

        click(all(card, ActionChip::class.java)[1])

        assertTrue(outcome.skipped)
        assertNull(outcome.answers)
    }

    fun testThePickerRendersAsASingleQuestionAndAsTwo() {
        Motion.enabled = false
        val single = cardFor(dateQuestion)
        single.choiceRows[0].press()
        val column = JPanel(java.awt.BorderLayout()).apply { add(single, java.awt.BorderLayout.NORTH) }
        SnapshotSupport.render(column, 900, 420, "question-card")
        val narrow = cardFor(dateQuestion)
        narrow.choiceRows[0].press()
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(narrow, java.awt.BorderLayout.NORTH) }, 420, 520, "question-card-narrow")

        val two = cardFor(dateQuestion, partsQuestion)
        two.choiceRows[1].press()
        two.choiceRows[4].press()
        two.choiceRows[5].press()
        all(two, JBTextField::class.java).last().text = "Everywhere except Terms"
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(two, java.awt.BorderLayout.NORTH) }, 900, 760, "question-card-two")
    }

    fun testAQuestionKeepsItsLastLineWhenItFitsAWrapByAHair() {
        Motion.enabled = false
        val card = cardFor(dateQuestion)
        val holder = JPanel(java.awt.BorderLayout()).apply { add(card, java.awt.BorderLayout.NORTH) }
        SnapshotSupport.render(holder, 420, 520, "question-card-narrow")

        val questionText = all(card, ProseText::class.java).first()
        val lineHeight = questionText.getFontMetrics(questionText.font).height
        assertTrue("the question is three lines at this width and must not be measured as two, height was ${questionText.height}", questionText.height >= lineHeight * 3)
    }

    fun testAQuestionFromClaudeAppearsInTheConversationAndLeavesWhenSkipped() {
        val request = PermissionRequest(
            "req-q", "AskUserQuestion", "AskUserQuestion", null,
            JsonParser.parseString(
                """{"questions":[{"question":"Which colour?","header":"Colour","multiSelect":false,
                    "options":[{"label":"Red","description":"Choose red."},{"label":"Blue","description":"Choose blue."}]}]}""",
            ).asJsonObject,
            com.google.gson.JsonArray(),
        )
        assertEquals(1, askedQuestionsOf(request.input).size)
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("question-view"), emptyList())
        val view = TranscriptView(project, session)
        view.setSize(900, 700)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)

        val show = TranscriptView::class.java.getDeclaredMethod("showPermission", PermissionRequest::class.java).apply { isAccessible = true }
        show.invoke(view, request)
        val card = all(view, QuestionCard::class.java).single()
        assertTrue("a question is no longer turned away with a note", all(view, NoteRow::class.java).isEmpty())

        click(all(card, ActionChip::class.java)[1])
        assertTrue("the card leaves once it is dealt with", all(view, QuestionCard::class.java).isEmpty())
        view.dispose()
    }

    fun testACardWaitingForClaudeCodeCannotBeSentUntilItIsConnected() {
        val outcome = Outcome()
        val card = QuestionCard(listOf(dateQuestion))
        val (send, skip) = all(card, ActionChip::class.java)

        card.choiceRows[0].press()
        assertFalse("not live yet", card.isLive)
        assertFalse("an answer is chosen but Claude Code is not waiting for it", send.isEnabled)
        assertFalse(skip.isEnabled)

        card.bind(onAnswer = { outcome.answers = it }, onSkip = { outcome.skipped = true })

        assertTrue(card.isLive)
        assertTrue("the pick made while waiting is kept", send.isEnabled)
        assertTrue(skip.isEnabled)
        click(send)
        assertEquals(mapOf(dateQuestion.question to dateQuestion.options[0].label), outcome.answers)
    }

    fun testAWaitingQuestionSaysWhatItIsWaitingFor() {
        Motion.enabled = false
        val card = QuestionCard(listOf(dateQuestion))
        card.choiceRows[1].press()
        card.revealWaitingHint()
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(card, java.awt.BorderLayout.NORTH) }, 900, 420, "question-card-waiting")
        assertTrue("the hint takes room under the buttons", card.height > 250)

        card.bind(onAnswer = {}, onSkip = {})
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(card, java.awt.BorderLayout.NORTH) }, 900, 420, "question-card-live")
    }

    private fun viewWithQuestion(): TranscriptView {
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("question-early"), emptyList())
        val view = TranscriptView(project, session)
        view.setSize(900, 700)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)
        return view
    }

    private fun questionInput() = JsonParser.parseString(
        """{"questions":[{"question":"Which colour?","header":"Colour","multiSelect":false,
            "options":[{"label":"Red","description":"Choose red."},{"label":"Blue","description":"Choose blue."}]}]}""",
    ).asJsonObject

    private fun invoke(view: TranscriptView, name: String, vararg arguments: Any) {
        val method = TranscriptView::class.java.declaredMethods.first { it.name == name && it.parameterCount == arguments.size }
        method.isAccessible = true
        method.invoke(view, *arguments)
    }

    fun testAQuestionShowsAtOnceThenBecomesLiveWhenClaudeCodeAsksForTheAnswer() {
        val view = viewWithQuestion()

        invoke(view, "showAskedQuestion", "toolu_q1", questionInput())
        val card = all(view, QuestionCard::class.java).single()
        assertFalse("shown before Claude Code has asked, as when a notch app is holding the question", card.isLive)

        val request = PermissionRequest("req-q1", "AskUserQuestion", "AskUserQuestion", null, questionInput(), com.google.gson.JsonArray(), toolUseId = "toolu_q1")
        invoke(view, "showPermission", request)

        assertSame("the request finds the card already on screen", card, all(view, QuestionCard::class.java).single())
        assertTrue(card.isLive)
        view.dispose()
    }

    fun testAQuestionAnsweredElsewhereLeavesTheScreen() {
        val view = viewWithQuestion()
        invoke(view, "showAskedQuestion", "toolu_q2", questionInput())
        assertEquals(1, all(view, QuestionCard::class.java).size)

        invoke(view, "dropQuestionCard", "toolu_q2")

        assertTrue("its result arrived in the transcript, so there is nothing left to ask", all(view, QuestionCard::class.java).isEmpty())
        view.dispose()
    }

    fun testTheSameQuestionReportedTwiceIsShownOnce() {
        val view = viewWithQuestion()

        invoke(view, "showAskedQuestion", "toolu_q3", questionInput())
        invoke(view, "showAskedQuestion", "toolu_q3", questionInput())

        assertEquals(1, all(view, QuestionCard::class.java).size)
        view.dispose()
    }

    fun testAnUnreadableQuestionFallsBackToANote() {
        val request = PermissionRequest("req-bad", "AskUserQuestion", "AskUserQuestion", null, JsonParser.parseString("""{"questions":[]}""").asJsonObject, com.google.gson.JsonArray())
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("question-bad"), emptyList())
        val view = TranscriptView(project, session)
        view.setSize(900, 700)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)

        TranscriptView::class.java.getDeclaredMethod("showPermission", PermissionRequest::class.java).apply { isAccessible = true }.invoke(view, request)

        assertTrue(all(view, QuestionCard::class.java).isEmpty())
        assertEquals("one note says the question could not be shown", 1, all(view, NoteRow::class.java).size)
        view.dispose()
    }
}
