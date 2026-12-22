package com.visionassistant.infrastructure.android

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w390dp-h844dp-mdpi", application = android.app.Application::class)
class LexiconRobolectricTest {
    @Test fun switchesBetweenBothInstalledLexicons() {
        val graph = DataGraph(ApplicationProvider.getApplicationContext())
        try {
            assertEquals(80, graph.loadObjectLexicon(80).size)
            assertEquals(365, graph.loadObjectLexicon(365).size)
        } finally {
            graph.close()
        }
    }
}
