package org.example.proect.lavka.service;

import org.example.proect.lavka.dto.SeenItem;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.stream.LongStream;
import static org.assertj.core.api.Assertions.*;

class CatalogCursorTest {
    @Test void scans37295IdsOnceRegardlessOfCollationOrPageSize() {
        var rows = LongStream.rangeClosed(1,37295)
                .mapToObj(i -> new SeenItem((i%3==0 ? "Я" : i%3==1 ? "A" : "№") + (40000-i), "", i*3))
                .toList();
        String cursor = "!";
        int offset = 0;
        while (offset < rows.size()) {
            assertThat(CatalogCursor.afterId(cursor)).isEqualTo(offset*3L);
            int next = Math.min(rows.size(), offset + (offset % 2 == 0 ? 99 : 50));
            cursor = CatalogCursor.advance(cursor, rows.subList(offset, next), next < rows.size(), () -> rows);
            assertThat(cursor.length()).isLessThanOrEqualTo(191);
            offset = next;
        }
        assertThat(cursor).isEqualTo("A1");
    }

    @Test void failsClosedOnGapsDuplicateKeysOldCursorAndConcurrentChanges() {
        var a = new SeenItem("Z","",2L);
        var b = new SeenItem("A","",5L);
        var c = new SeenItem("B","",10L);
        var rows = List.of(a,b,c);
        var checkpoint = CatalogCursor.advance("!", List.of(a), true, () -> rows);
        assertThatThrownBy(() -> CatalogCursor.advance(checkpoint,List.of(c),false,()->rows))
                .hasMessageContaining("COVERAGE_CHANGED");
        assertThatThrownBy(() -> CatalogCursor.advance(checkpoint,List.of(b,c),false,()->List.of(b,c)))
                .hasMessageContaining("COVERAGE_CHANGED");
        assertThatThrownBy(() -> CatalogCursor.advance(checkpoint,List.of(a,b),true,()->rows))
                .hasMessageContaining("COVERAGE_CHANGED");
        assertThatThrownBy(() -> CatalogCursor.fingerprint(List.of(a,b,new SeenItem(" Z ","",11L))))
                .hasMessageContaining("SKU_AMBIGUOUS");
        assertThatThrownBy(() -> CatalogCursor.afterId("A-123")).hasMessageContaining("RESTART_REQUIRED");
    }
}
