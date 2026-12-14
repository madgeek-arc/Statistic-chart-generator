package gr.uoa.di.madgik.ChartDataFormatter;

import gr.uoa.di.madgik.ChartDataFormatter.DataFormatter.DataFormatter.DataFormationException;
import gr.uoa.di.madgik.ChartDataFormatter.DataFormatter.EChartsDataFormatter;
import gr.uoa.di.madgik.ChartDataFormatter.DataFormatter.GoogleChartsDataFormatter;
import gr.uoa.di.madgik.ChartDataFormatter.DataFormatter.HighChartsDataFormatter;
import gr.uoa.di.madgik.ChartDataFormatter.DataFormatter.SupportedChartTypes;
import gr.uoa.di.madgik.ChartDataFormatter.JsonRepresentation.HighChartsDataRepresentation.ArrayOfValues;
import gr.uoa.di.madgik.ChartDataFormatter.JsonRepresentation.ResponseBody.EChartsJsonResponse;
import gr.uoa.di.madgik.ChartDataFormatter.JsonRepresentation.ResponseBody.GoogleChartsJsonResponse;
import gr.uoa.di.madgik.ChartDataFormatter.JsonRepresentation.ResponseBody.HighChartsJsonResponse;
import gr.uoa.di.madgik.statstool.domain.Result;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Multi-series x-axis categories are the union of every series' x values. When the request orders by x and all
 * categories are plain numbers, they are sorted numerically; any other request keeps first-seen order.
 */
class MultiSeriesCategoryOrderTest {

    private static Result resultOf(List<?>... rows) {
        Result r = new Result();
        List<List<?>> rowList = new ArrayList<>();
        for (List<?> row : rows) rowList.add(row);
        r.setRows(rowList);
        return r;
    }

    /** Series 1 lacks 2007 and 2010, which only series 2 has. */
    private static List<Result> disjointYears() {
        return Arrays.asList(
            resultOf(Arrays.asList("1", "2006"), Arrays.asList("2", "2008"), Arrays.asList("3", "2009"),
                     Arrays.asList("4", "2011")),
            resultOf(Arrays.asList("10", "2006"), Arrays.asList("20", "2007"), Arrays.asList("30", "2010"),
                     Arrays.asList("40", "2011")));
    }

    private static final List<String> FIRST_SEEN = Arrays.asList("2006", "2008", "2009", "2011", "2007", "2010");
    private static final List<String> ASCENDING = Arrays.asList("2006", "2007", "2008", "2009", "2010", "2011");

    private static HighChartsJsonResponse highCharts(List<Result> results, String orderBy) throws DataFormationException {
        HighChartsDataFormatter formatter = new HighChartsDataFormatter();
        formatter.orderBy(orderBy);
        return highCharts(formatter, results);
    }

    private static HighChartsJsonResponse highCharts(HighChartsDataFormatter formatter, List<Result> results)
            throws DataFormationException {
        List<SupportedChartTypes> types = new ArrayList<>(Collections.nCopies(results.size(), SupportedChartTypes.line));
        List<String> names = new ArrayList<>();
        for (int i = 1; i <= results.size(); i++) names.add("s" + i);
        return formatter.toJsonResponse(results, types, names, false);
    }

    private static List<Number> values(HighChartsJsonResponse response, int series) {
        return ((ArrayOfValues) response.getDataSeries().get(series)).getData();
    }

    /** x → y of one series, read back from the response, to check values stay with their category. */
    private static Map<String, Number> pairs(HighChartsJsonResponse response, int series) {
        Map<String, Number> map = new HashMap<>();
        List<String> cats = response.getxAxis_categories();
        List<Number> data = values(response, series);
        for (int i = 0; i < cats.size(); i++) map.put(cats.get(i), data.get(i));
        return map;
    }

    @Test
    void numericCategoriesAreSortedAndValuesFollowThem() throws Exception {
        HighChartsJsonResponse response = highCharts(disjointYears(), null);

        assertEquals(ASCENDING, response.getxAxis_categories());
        assertEquals(Arrays.asList(1, 2, 3, 4), Arrays.asList(
            pairs(response, 0).get("2006").intValue(), pairs(response, 0).get("2008").intValue(),
            pairs(response, 0).get("2009").intValue(), pairs(response, 0).get("2011").intValue()));
        assertNull(pairs(response, 0).get("2007"));
        assertNull(pairs(response, 0).get("2010"));
        assertEquals(20, pairs(response, 1).get("2007").intValue());
        assertEquals(30, pairs(response, 1).get("2010").intValue());
        assertNull(pairs(response, 1).get("2008"));
    }

    @Test
    void orderByXaxisSorts() throws Exception {
        assertEquals(ASCENDING, highCharts(disjointYears(), "xaxis").getxAxis_categories());
        assertEquals(ASCENDING, highCharts(disjointYears(), " ").getxAxis_categories());
    }

    @Test
    void valueOrderingsKeepTheServerOrder() throws Exception {
        for (String orderBy : Arrays.asList("yaxis", "stacked", "pinned")) {
            assertEquals(FIRST_SEEN, highCharts(disjointYears(), orderBy).getxAxis_categories(), orderBy);
        }
    }

    @Test
    void formatterWithoutOrderByKeepsFirstSeenOrder() throws Exception {
        assertEquals(FIRST_SEEN, highCharts(new HighChartsDataFormatter(), disjointYears()).getxAxis_categories());
    }

    @Test
    void anyNonNumericCategoryKeepsFirstSeenOrder() throws Exception {
        List<Result> results = Arrays.asList(
            resultOf(Arrays.asList("1", "2008"), Arrays.asList("2", null)),
            resultOf(Arrays.asList("3", "2006")));

        assertEquals(Arrays.asList("2008", "null", "2006"), highCharts(results, null).getxAxis_categories());
    }

    @Test
    void numbersStoredAsTextSortNumerically() throws Exception {
        List<Result> results = Arrays.asList(
            resultOf(Arrays.asList("1", "1"), Arrays.asList("2", "10")),
            resultOf(Arrays.asList("3", "2"), Arrays.asList("4", "-1"), Arrays.asList("5", "1.5")));

        assertEquals(Arrays.asList("-1", "1", "1.5", "2", "10"), highCharts(results, null).getxAxis_categories());
    }

    @Test
    void singleSeriesKeepsItsOrder() throws Exception {
        List<Result> results = Collections.singletonList(
            resultOf(Arrays.asList("1", "2010"), Arrays.asList("2", "2006")));

        assertEquals(Arrays.asList("2010", "2006"), highCharts(results, null).getxAxis_categories());
    }

    @Test
    void twoGroupByRowsAreSortedPerSeries() throws Exception {
        // [y, x, series] rows: the third column names the series
        List<Result> results = Arrays.asList(
            resultOf(Arrays.asList("1", "2008", "A"), Arrays.asList("2", "2006", "B")),
            resultOf(Arrays.asList("3", "2007", "A")));

        HighChartsJsonResponse response = highCharts(results, null);

        assertEquals(Arrays.asList("2006", "2007", "2008"), response.getxAxis_categories());
        int a = response.getDataSeriesNames().indexOf("A");
        int b = response.getDataSeriesNames().indexOf("B");
        assertEquals(Arrays.asList(null, 3, 1), values(response, a).stream().map(v -> v == null ? null : v.intValue()).toList());
        assertEquals(Arrays.asList(2, null, null), values(response, b).stream().map(v -> v == null ? null : v.intValue()).toList());
    }

    @Test
    void mixedOneAndTwoGroupByResultsAreSorted() throws Exception {
        // A plain [y, x] series next to a [y, x, series] result
        List<Result> results = Arrays.asList(
            resultOf(Arrays.asList("1", "2008"), Arrays.asList("2", "2010")),
            resultOf(Arrays.asList("3", "2009", "B"), Arrays.asList("4", "2007", "C")));

        HighChartsJsonResponse response = highCharts(results, null);

        assertEquals(Arrays.asList("2007", "2008", "2009", "2010"), response.getxAxis_categories());
        int s1 = response.getDataSeriesNames().indexOf("s1");
        int b = response.getDataSeriesNames().indexOf("B");
        int c = response.getDataSeriesNames().indexOf("C");
        assertEquals(Arrays.asList(null, 1, null, 2), values(response, s1).stream().map(v -> v == null ? null : v.intValue()).toList());
        assertEquals(Arrays.asList(null, null, 3, null), values(response, b).stream().map(v -> v == null ? null : v.intValue()).toList());
        assertEquals(Arrays.asList(4, null, null, null), values(response, c).stream().map(v -> v == null ? null : v.intValue()).toList());
    }

    @Test
    void googleChartsRowsAreSorted() throws Exception {
        GoogleChartsDataFormatter formatter = new GoogleChartsDataFormatter();
        formatter.orderBy(null);
        GoogleChartsJsonResponse response = formatter.toJsonResponse(disjointYears(),
            Arrays.asList(SupportedChartTypes.line, SupportedChartTypes.line), Arrays.asList("s1", "s2"));

        List<Object> xs = response.getDataTable().stream().map(row -> row.get(0)).toList();
        assertEquals(ASCENDING, xs);
        List<Object> row2007 = response.getDataTable().get(1);
        assertEquals("2007", row2007.get(0));
        assertNull(row2007.get(1), "series 1 has no 2007: " + row2007);
        assertEquals("20", String.valueOf(row2007.get(2)), "2007 keeps series 2's value: " + row2007);
    }

    @Test
    void eChartsCategoriesAreSorted() throws Exception {
        EChartsDataFormatter formatter = new EChartsDataFormatter();
        formatter.orderBy(null);
        EChartsJsonResponse response = formatter.toJsonResponse(disjointYears(),
            Arrays.asList(SupportedChartTypes.line, SupportedChartTypes.line), Arrays.asList("s1", "s2"));

        assertEquals(ASCENDING, response.getxAxis_categories());
        List<Number> s2 = ((ArrayOfValues) response.getDataSeries().get(1)).getData();
        assertEquals(20, s2.get(1).intValue()); // 2007
        assertEquals(30, s2.get(4).intValue()); // 2010
    }
}
