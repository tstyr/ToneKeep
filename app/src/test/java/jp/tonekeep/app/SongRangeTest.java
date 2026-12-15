package jp.tonekeep.app;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class SongRangeTest {
    @Test public void midiOctavesAndJapaneseRegistersAgree() {
        assertEquals(60,SongRange.note("C4"));
        assertEquals(60,SongRange.note("mid2C"));
        assertEquals(69,SongRange.note("hiA"));
        assertEquals(75,SongRange.note("D♯5"));
        assertEquals(75,SongRange.note("E♭5"));
        assertEquals("B3",SongRange.iso(SongRange.note("C4")-1));
        assertEquals("mid2A",SongRange.japanese(SongRange.note("hiA")-12));
        assertEquals("C3",SongRange.iso(SongRange.note("G3")+5-12));
    }
    @Test public void recommendedKeysAccountForLowNotesAndSustainedHighNotes() throws Exception {
        var voice=new JSONObject().put("low",53).put("stable",69).put("high",73).put("mainLow",55).put("mainHigh",67);
        var song=new JSONObject().put("schema",1).put("low",57).put("high",73).put("mainLow",60).put("mainHigh",71);
        SongRange.validate(song);
        var best=SongRange.recommend(new SongRange.ViewData(song,0,"fixture"),voice,0).get(0);
        assertTrue(best.key()<0);
        assertTrue(best.key()>=-5);
        assertEquals(3,SongRange.recommend(new SongRange.ViewData(song,0,"fixture"),voice,0).size());
    }
    @Test public void invertedAndOutOfRangeDataCannotBeSaved() throws Exception {
        for(int high:new int[]{55,128}){
            try {
                SongRange.validate(new JSONObject().put("schema",1).put("low",57).put("high",high));
                fail();
            }catch(java.io.IOException expected){ }
        }
    }
}
