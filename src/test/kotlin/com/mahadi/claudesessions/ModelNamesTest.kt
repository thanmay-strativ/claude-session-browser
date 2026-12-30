package com.mahadi.claudesessions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelNamesTest {

    @Test
    fun `a current model id reads as its name and version`() {
        assertEquals("Sonnet 5.5", ModelNames.label("claude-sonnet-5-5"))
        assertEquals("Fable 5.2", ModelNames.label("claude-fable-5-2"))
        assertEquals("Haiku 5.5", ModelNames.label("claude-haiku-5-5"))
    }

    @Test
    fun `older id styles and dated ids still read well`() {
        assertEquals("Opus 4.1", ModelNames.label("claude-opus-4-1-20250805"))
        assertEquals("Sonnet 4", ModelNames.label("claude-sonnet-4-20250514"))
        assertEquals("Sonnet 3.5", ModelNames.label("claude-3-5-sonnet-20241022"))
        assertEquals("Opus 3", ModelNames.label("claude-3-opus-20240229"))
    }

    @Test
    fun `a context-size suffix is ignored`() {
        assertEquals("Sonnet 5.5", ModelNames.label("claude-sonnet-5-5[1m]"))
    }

    @Test
    fun `a short name has no version to show`() {
        assertEquals("Sonnet", ModelNames.label("sonnet"))
    }

    @Test
    fun `an id it cannot read is shown as it is, and nothing gives nothing`() {
        assertEquals("some-other-model", ModelNames.label("some-other-model"))
        assertNull(ModelNames.label(null))
        assertNull(ModelNames.label("  "))
    }

    @Test
    fun `every offered model's label is what its own id reads as`() {
        ModelNames.CHOICES.forEach { choice -> assertEquals(choice.id, choice.label, ModelNames.label(choice.id)) }
    }

    @Test
    fun `a short name saved by an earlier version becomes the listed model of that family`() {
        assertEquals("claude-sonnet-5-6", ModelNames.migrated("sonnet"))
        assertEquals("claude-opus-5-6", ModelNames.migrated("opus"))
    }

    @Test
    fun `a saved pick that a newer model replaced moves up to it`() {
        assertEquals("claude-sonnet-5-6", ModelNames.migrated("claude-sonnet-5-5"))
        assertEquals("claude-opus-5-6", ModelNames.migrated("claude-opus-5-5"))
    }

    @Test
    fun `an id, or nothing, is left alone when migrating`() {
        assertEquals("claude-haiku-5-5", ModelNames.migrated("claude-haiku-5-5"))
        assertEquals("custom-model", ModelNames.migrated("custom-model"))
        assertNull(ModelNames.migrated(null))
        assertNull(ModelNames.migrated(""))
    }
}
