package com.mszlu.blog.service.diarychat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompanionPreferenceTest {
    @Test
    void explicitModesRespectHelpAndCrisis() {
        assertTrue(CompanionPreference.strategy("listen", "吐槽", "default", false).contains("不追问"));
        assertTrue(CompanionPreference.strategy("short", null, "default", false).contains("简短"));
        assertEquals("default", CompanionPreference.strategy("listen", "求助", "default", false));
        assertEquals("safe", CompanionPreference.strategy("short", "吐槽", "safe", true));
        assertEquals("default", CompanionPreference.strategy("unknown", "吐槽", "default", false));
    }
}
