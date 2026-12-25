package com.qplay.app;

import static org.junit.Assert.assertArrayEquals;
import org.junit.Test;

public class AbiCompatTest {
    @Test public void keepsDistinctLegacyAbis() {
        assertArrayEquals(new String[] {"armeabi-v7a", "armeabi"},
                AbiCompat.legacyAbis("armeabi-v7a", "armeabi"));
    }

    @Test public void skipsAbsentOrRepeatedSecondaryAbi() {
        for (String secondary : new String[] {null, "", "unknown", "UNKNOWN", "armeabi-v7a"}) {
            assertArrayEquals(new String[] {"armeabi-v7a"},
                    AbiCompat.legacyAbis("armeabi-v7a", secondary));
        }
    }

    @Test public void emptyPrimaryIsUnknown() {
        assertArrayEquals(new String[] {"unknown"}, AbiCompat.legacyAbis(null, null));
        assertArrayEquals(new String[] {"unknown"}, AbiCompat.legacyAbis("", ""));
    }
}
