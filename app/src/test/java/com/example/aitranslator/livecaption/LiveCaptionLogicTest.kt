package com.example.aitranslator.livecaption

import android.view.accessibility.AccessibilityEvent
import com.example.aitranslator.settings.SourceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCaptionLogicTest {

    @Test
    fun `cleanCollectedLines strips noise tags, system controls, and duplicates`() {
        val raw = listOf(
            "Live Caption",
            "(Music) Hello everyone! [Applause]",
            "(Laughter)",
            "Hello everyone!",
            "Settings",
            "How are you today?"
        )
        val cleaned = LiveCaptionAccessibilityService.cleanCollectedLines(raw)
        assertEquals("Hello everyone! How are you today?", cleaned)
    }

    @Test
    fun `extractSmartChunk keeps latest sentences within maxSentences and splits dialogue dashes`() {
        val full = "Sentence one. Sentence two. - Hey there! - I am fine. Sentence five."
        val chunk = LiveCaptionAccessibilityService.extractSmartChunk(full, maxSentences = 3)
        assertEquals("- Hey there!\n- I am fine.\nSentence five.", chunk)
    }

    @Test
    fun `extractSmartChunk splits CJK sentences cleanly`() {
        val full = "你好。你叫什么名字？我很好！"
        val chunk = LiveCaptionAccessibilityService.extractSmartChunk(full, maxSentences = 2)
        assertEquals("你叫什么名字？\n我很好！", chunk)
    }

    @Test
    fun `extractSmartChunk keeps last long sentence even if exceeding char budget`() {
        val longSentence = "a".repeat(500)
        val chunk = LiveCaptionAccessibilityService.extractSmartChunk("Short. $longSentence", maxSentences = 4, maxChars = 450)
        assertEquals(longSentence, chunk)
    }

    @Test
    fun `normalizeCacheKey normalizes whitespace, case, and Latin or CJK trailing punctuation`() {
        assertEquals("hello world", LiveCaptionCoordinator.normalizeCacheKey("  Hello   World?! "))
        assertEquals("你好世界", LiveCaptionCoordinator.normalizeCacheKey("你好世界。"))
    }

    @Test
    fun `adaptEndingPunctuation matches source question and exclamation marks`() {
        assertEquals("Bạn khỏe không?", LiveCaptionCoordinator.adaptEndingPunctuation("How are you?", "Bạn khỏe không."))
        assertEquals("Bạn khỏe không?", LiveCaptionCoordinator.adaptEndingPunctuation("元気ですか？", "Bạn khỏe không."))
        assertEquals("Cẩn thận!", LiveCaptionCoordinator.adaptEndingPunctuation("Watch out!", "Cẩn thận."))
        assertEquals("Xin chào.", LiveCaptionCoordinator.adaptEndingPunctuation("Hello.", "Xin chào,"))
    }

    @Test
    fun `isCompleteSentence and isCacheWorthy handle English and CJK correctly`() {
        assertTrue(LiveCaptionCoordinator.isCompleteSentence("Done.", index = 0, totalLines = 1))
        assertTrue(LiveCaptionCoordinator.isCompleteSentence("わかりました。", index = 0, totalLines = 1))
        assertFalse(LiveCaptionCoordinator.isCompleteSentence("I think", index = 1, totalLines = 2))
        assertTrue(LiveCaptionCoordinator.isCompleteSentence("I think", index = 0, totalLines = 2))
        assertTrue(LiveCaptionCoordinator.isCacheWorthy("Wait,", index = 0, totalLines = 1))
        assertTrue(LiveCaptionCoordinator.isCacheWorthy("你好，", index = 0, totalLines = 1))
    }

    @Test
    fun `needsAiContextRefinement filters trivial English greetings and supports CJK`() {
        assertFalse(LiveCaptionCoordinator.needsAiContextRefinement("Hello", "hello", alreadyRefined = false))
        assertFalse(LiveCaptionCoordinator.needsAiContextRefinement("I know you.", "i know you", alreadyRefined = true))
        assertTrue(LiveCaptionCoordinator.needsAiContextRefinement("I know you.", "i know you", alreadyRefined = false))
        assertTrue(LiveCaptionCoordinator.needsAiContextRefinement("你现在去哪里？", "你现在去哪里", alreadyRefined = false, SourceLanguage.CHINESE))
        assertFalse(LiveCaptionCoordinator.needsAiContextRefinement("好", "好", alreadyRefined = false, SourceLanguage.CHINESE))
    }

    @Test
    fun `cleanCollectedLines preserves spoken dialogue after arbitrary sound cues`() {
        val raw = listOf(
            "(panting) Run!",
            "(gunshot) Get down!",
            "(chuckles) Nice try. [door slams]",
            "(music play"
        )
        val cleaned = LiveCaptionAccessibilityService.cleanCollectedLines(raw)
        assertEquals("Run! Get down! Nice try.", cleaned)
    }

    @Test
    fun `extractSmartChunk does not split common movie titles and abbreviations`() {
        val full = "Dr. House, wait! Mr. Smith and Capt. Rogers are here."
        val chunk = LiveCaptionAccessibilityService.extractSmartChunk(full, maxSentences = 4)
        assertEquals("Dr. House, wait!\nMr. Smith and Capt. Rogers are here.", chunk)
    }

    @Test
    fun `shouldSkipUnstableDraft filters short fragments and trailing English stopwords`() {
        assertTrue(LiveCaptionCoordinator.shouldSkipUnstableDraft("The", "", SourceLanguage.ENGLISH))
        assertTrue(LiveCaptionCoordinator.shouldSkipUnstableDraft("I went to", "I went", SourceLanguage.ENGLISH))
        assertFalse(LiveCaptionCoordinator.shouldSkipUnstableDraft("I went home", "I went", SourceLanguage.ENGLISH))
        assertTrue(LiveCaptionCoordinator.shouldSkipUnstableDraft("你好", "", SourceLanguage.CHINESE))
        assertFalse(LiveCaptionCoordinator.shouldSkipUnstableDraft("你好吗", "", SourceLanguage.CHINESE))
    }

    @Test
    fun `isSystemControl matches exact control labels without dropping movie dialogue`() {
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("Close"))
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("  Settings  "))
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("Live Caption"))
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("Live Caption is on"))
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("Collapse"))

        assertFalse(LiveCaptionAccessibilityService.isSystemControl("Stay close to me!"))
        assertFalse(LiveCaptionAccessibilityService.isSystemControl("The bridge is going to collapse."))
        assertFalse(LiveCaptionAccessibilityService.isSystemControl("Check the settings on the console."))
        assertFalse(LiveCaptionAccessibilityService.isSystemControl("We need to expand the search."))

        val cleaned = LiveCaptionAccessibilityService.cleanCollectedLines(
            listOf("Close", "Stay close to me!", "The bridge collapsed.")
        )
        assertEquals("Stay close to me! The bridge collapsed.", cleaned)
    }

    @Test
    fun `isSystemControl filters language badges with locale suffixes without dropping dialogue`() {
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("Tiếng Anh (Hoa Kỳ)"))
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("Tiếng Trung (Giản thể)"))
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("English (United States)"))
        assertTrue(LiveCaptionAccessibilityService.isSystemControl("Japanese (Japan)"))

        assertFalse(LiveCaptionAccessibilityService.isSystemControl("Do you speak English?"))
        assertFalse(LiveCaptionAccessibilityService.isSystemControl("English is hard."))
    }

    @Test
    fun `pickPrimaryCaptionIndex prefers longest caption text over shorter trailing badge`() {
        val candidates = listOf(
            LiveCaptionAccessibilityService.CaptionBoundsCandidate(
                text = "Did you wash your hands for dinner? And Looks",
                width = 832,
                height = 107
            ),
            LiveCaptionAccessibilityService.CaptionBoundsCandidate(
                text = "EN-US",
                width = 557,
                height = 181
            )
        )
        assertEquals(0, LiveCaptionAccessibilityService.pickPrimaryCaptionIndex(candidates))
    }

    @Test
    fun `shouldHandleEvent ignores content-changed events from unrelated apps`() {
        assertFalse(
            LiveCaptionAccessibilityService.shouldHandleEvent(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                "com.google.android.youtube"
            )
        )
        assertTrue(
            LiveCaptionAccessibilityService.shouldHandleEvent(
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                "com.google.android.as"
            )
        )
        assertTrue(
            LiveCaptionAccessibilityService.shouldHandleEvent(
                AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                "com.google.android.youtube"
            )
        )
    }

    @Test
    fun `mergeIntoRollingHistory preserves earlier sentences across short utterances and handles repeats`() {
        val initial = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = emptyList(),
            incomingSources = listOf("I think we should leave right now.", "Ok.")
        )
        assertEquals(listOf("I think we should leave right now.", "Ok."), initial.map { it.source })

        // Google Live Caption cuộn mất câu dài đầu tiên và thêm nhiều câu rất ngắn -> lịch sử vẫn giữ câu dài
        val afterShort = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = initial,
            incomingSources = listOf("Ok.", "Hey.", "Yeah.")
        )
        assertEquals(
            listOf("I think we should leave right now.", "Ok.", "Hey.", "Yeah."),
            afterShort.map { it.source }
        )

        // Lặp lại đúng câu ngắn "Yeah." liên tiếp -> vẫn nối thêm lần 2
        val afterRepeat = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = afterShort,
            incomingSources = listOf("Hey.", "Yeah.", "Yeah.")
        )
        assertEquals(
            listOf("I think we should leave right now.", "Ok.", "Hey.", "Yeah.", "Yeah."),
            afterRepeat.map { it.source }
        )

        // Không nhầm "No." với "Nobody knows." là mở rộng câu
        val noSentence = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = listOf(LiveCaptionCoordinator.RollingEntry("No.", "no")),
            incomingSources = listOf("Nobody knows."),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(listOf("No.", "Nobody knows."), noSentence.map { it.source })
    }

    @Test
    fun `mergeIntoRollingHistory handles ASR tail revision and tentative period removal without duplicating`() {
        val base = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = emptyList(),
            incomingSources = listOf("Hello.", "How are you?", "I am fine.")
        )

        // 1. Live Caption tạm xóa dấu chấm ở câu cuối để nói tiếp -> rút câu cuối khỏi lịch sử ở Hybrid, không lặp A, B
        val reopenedHybrid = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = base,
            incomingSources = listOf("Hello.", "How are you?"),
            activeDraftSource = "I am fine thank you",
            popReopenedLast = true
        )
        assertEquals(listOf("Hello.", "How are you?"), reopenedHybrid.map { it.source })

        // 2. Ở AI_ONLY (popReopenedLast = false): giữ câu cuối tránh nháy mất chữ nhưng không lặp A, B
        val reopenedAiOnly = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = base,
            incomingSources = listOf("Hello.", "How are you?"),
            activeDraftSource = "I am fine thank you",
            popReopenedLast = false
        )
        assertEquals(listOf("Hello.", "How are you?", "I am fine."), reopenedAiOnly.map { it.source })

        // 3. ASR sửa câu cuối tại chỗ ([A, B, C] -> [A, B, C']) -> cập nhật tại chỗ, không lặp cả khung
        val revisedLast = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = base,
            incomingSources = listOf("Hello.", "How are you?", "I am fine thank you.")
        )
        assertEquals(
            listOf("Hello.", "How are you?", "I am fine thank you."),
            revisedLast.map { it.source }
        )

        // 4. Lịch sử 1 câu bị bỏ dấu chấm để nói tiếp -> rút câu đó về nháp
        val singleReopened = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = listOf(LiveCaptionCoordinator.RollingEntry("I am fine.", "i am fine")),
            incomingSources = emptyList(),
            activeDraftSource = "I am fine thank you",
            popReopenedLast = true
        )
        assertEquals(emptyList<String>(), singleReopened.map { it.source })

        // 5. Không nhầm lời lặp ngắn "Ok." sau "Wait here." là sửa câu "Wait here."
        val unrelatedRepeat = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = listOf(
                LiveCaptionCoordinator.RollingEntry("Ok.", "ok"),
                LiveCaptionCoordinator.RollingEntry("Wait here.", "wait here")
            ),
            incomingSources = listOf("Ok.", "Let's go.")
        )
        assertEquals(
            listOf("Ok.", "Wait here.", "Ok.", "Let's go."),
            unrelatedRepeat.map { it.source }
        )

        // 6. [H-9 Scenario 1] tailOverlap == 1 == incoming.size với bản nháp sửa nhẹ không giữ tiền tố -> không nhân đôi câu 1
        val twoEntry = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = emptyList(),
            incomingSources = listOf("Hello.", "I am fine.")
        )
        val revisedDraftHybrid = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = twoEntry,
            incomingSources = listOf("Hello."),
            activeDraftSource = "I was fine thank you",
            popReopenedLast = true
        )
        assertEquals(listOf("Hello."), revisedDraftHybrid.map { it.source })

        val revisedDraftAiOnly = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = twoEntry,
            incomingSources = listOf("Hello."),
            activeDraftSource = "I was fine thank you",
            popReopenedLast = false
        )
        assertEquals(listOf("Hello.", "I am fine."), revisedDraftAiOnly.map { it.source })

        // 7. [H-9 Scenario 2] Lịch sử 1 câu bị ASR sửa lại không giữ tiền tố -> thay tại chỗ thay vì nhân đôi
        val singleEntry = listOf(LiveCaptionCoordinator.RollingEntry("We went to the store.", "we went to the store"))
        val singleRevised = LiveCaptionCoordinator.mergeIntoRollingHistory(
            existing = singleEntry,
            incomingSources = listOf("We went to the door.", "Let's go.")
        )
        assertEquals(
            listOf("We went to the door.", "Let's go."),
            singleRevised.map { it.source }
        )
    }

    @Test
    fun `cleanCollectedLines preserves legitimate repeated dialogue while deduplicating duplicate nodes`() {
        assertEquals(
            "No! Wait. No!",
            LiveCaptionAccessibilityService.cleanCollectedLines(listOf("No!\nWait.\nNo!"))
        )
        assertEquals(
            "Hello. World.",
            LiveCaptionAccessibilityService.cleanCollectedLines(listOf("Hello.\nWorld.", "Hello.\nWorld."))
        )
    }

    @Test
    fun `extractSmartChunk protects extended abbreviations and splits en-dash and em-dash dialogue`() {
        val full = "In the U.S. at 8 a.m. or 5 p.m., e.g. tools, i.e. hammers, etc. work fine. – Are you ready? — Yes, let's go."
        val chunk = LiveCaptionAccessibilityService.extractSmartChunk(full, maxSentences = 5)
        assertEquals(
            "In the U.S. at 8 a.m. or 5 p.m., e.g. tools, i.e. hammers, etc. work fine.\n– Are you ready?\n— Yes, let's go.",
            chunk
        )
    }
}
