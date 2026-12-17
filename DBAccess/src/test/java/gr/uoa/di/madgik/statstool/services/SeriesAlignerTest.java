package gr.uoa.di.madgik.statstool.services;

import gr.uoa.di.madgik.statstool.domain.Result;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SeriesAlignerTest {

    private static Result result(List<?>... rows) {
        Result r = new Result();
        for (List<?> row : rows) r.addRow(row);
        return r;
    }

    private static List<?> row(Object... values) {
        return Arrays.asList(values);
    }

    /** The x1 values shown, after checking that all series have the same ones. */
    private static List<Object> categories(List<Result> series) {
        List<List<Object>> all = series.stream()
                .map(r -> r.getRows().stream().<Object>map(row -> row.get(1)).toList()).toList();
        assertEquals(1, all.stream().distinct().count(), "series differ: " + all);
        return all.get(0);
    }

    private static List<Object> values(Result r) {
        return r.getRows().stream().<Object>map(row -> row.get(0)).toList();
    }

    @Test
    void xaxis_numbersAreSortedAsNumbers_missingLast() {
        List<Result> in = List.of(result(row("1", "10"), row("2", null)), result(row("3", "9"), row("4", "10")));
        for (String orderBy : new String[]{null, "", "xaxis"}) {
            List<Result> out = SeriesAligner.align(in, orderBy, false, 10);
            assertEquals(Arrays.asList("9", "10", null), categories(out));
            assertEquals(Arrays.asList(null, "1", "2"), values(out.get(0)));
            assertEquals(Arrays.asList("3", "4", null), values(out.get(1)));
        }
    }

    @Test
    void xaxis_textIsSortedAsText_andCut() {
        List<Result> out = SeriesAligner.align(
                List.of(result(row("1", "France")), result(row("1", "10"), row("1", "Austria"))), "xaxis", false, 2);
        assertEquals(List.of("10", "Austria"), categories(out));
    }

    @Test
    void yaxisAndStacked_sortByTheSumOfAllSeries() {
        List<Result> in = List.of(
                result(row("9", "a"), row("5", "b"), row(null, "c")),
                result(row("1.5E1", "b"), row("12", "c")));
        for (String orderBy : List.of("yaxis", "stacked")) {
            assertEquals(List.of("b", "c", "a"), categories(SeriesAligner.align(in, orderBy, false, 10)));
        }
    }

    @Test
    void pinned_firstSeriesCategoriesComeFirst() {
        List<Result> out = SeriesAligner.align(
                List.of(result(row("1", "a"), row("2", "b")), result(row("100", "c"), row("5", "a"), row("200", "d"))),
                "pinned", false, 3);
        assertEquals(List.of("a", "b", "d"), categories(out));
    }

    @Test
    void firstSeriesCategories_othersAreDropped() {
        List<Result> out = SeriesAligner.align(
                List.of(result(row("1", "a"), row("2", "b")), result(row("100", "c"), row("50", "a"))),
                "other", true, 10);
        assertEquals(List.of("b", "a"), categories(out));
        assertEquals(Arrays.asList(null, "50"), values(out.get(1)));
    }

    @Test
    void twoGroupByFields_areOneCategory() {
        List<Result> out = SeriesAligner.align(
                List.of(result(row("1", "2020", "a"), row("2", "2020", "b")), result(row("3", "2020", "b"))),
                "yaxis", false, 1);
        assertEquals(List.of(row("2", "2020", "b")), out.get(0).getRows());
        assertEquals(List.of(row("3", "2020", "b")), out.get(1).getRows());
    }

    @Test
    void emptySeries_getsNoValues() {
        List<Result> out = SeriesAligner.align(List.of(new Result(), result(row("1", "a"))), "xaxis", false, 5);
        assertEquals(Arrays.asList((Object) null), values(out.get(0)));
    }

    @Test
    void canAlign_checksTheRowShape() {
        assertTrue(SeriesAligner.canAlign(List.of(new Result(), result(row("1", "a"))), 1));
        assertFalse(SeriesAligner.canAlign(List.of(result(row("1"))), 1));
        assertFalse(SeriesAligner.canAlign(List.of(result(row("1", "a", "b"))), 1));
    }
}
