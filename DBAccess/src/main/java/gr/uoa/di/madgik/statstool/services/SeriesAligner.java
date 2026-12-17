package gr.uoa.di.madgik.statstool.services;

import gr.uoa.di.madgik.statstool.domain.Result;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Puts the separately queried series of a chart on the same categories and applies one limit to the chart, so a
 * missing value means that the series' result has no row for that category.
 */
final class SeriesAligner {

    private SeriesAligner() {}

    /** Whether every row is [y, x1, ..., xm] with m = xCount. */
    static boolean canAlign(List<Result> series, int xCount) {
        return series.stream().flatMap(r -> r.getRows().stream()).allMatch(row -> row.size() == xCount + 1);
    }

    /**
     * Returns one result per series with rows [y, x1, ..., xm] for the same categories in the same order; y is null
     * where the series has no such category.
     *
     * @param series the results, with more rows than the chart shows
     * @param orderBy null, blank or "xaxis": by x1 (numerically when all values are numbers, missing
     *                                 last); "yaxis", "stacked": by the sum of the series, largest first; "pinned":
     *                                 the first series' categories, then the rest, each by the sum; any other value:
     *                                 by the first series, largest first
     * @param firstSeriesCategories true to show only the categories of the first series
     * @param limit the number of categories to keep
     */
    static List<Result> align(List<Result> series, String orderBy, boolean firstSeriesCategories, int limit) {
        List<Map<List<Object>, Object>> values = new ArrayList<>();
        Set<List<Object>> categories = new LinkedHashSet<>();
        for (Result result : series) {
            Map<List<Object>, Object> byCategory = new HashMap<>();
            for (List<?> row : result.getRows()) {
                List<Object> category = new ArrayList<>(row.subList(1, row.size()));
                byCategory.putIfAbsent(category, row.get(0));
                if (values.isEmpty() || !firstSeriesCategories) {
                    categories.add(category);
                }
            }
            values.add(byCategory);
        }

        List<List<Object>> kept = categories.stream()
                .sorted(order(orderBy, values, categories))
                .limit(limit)
                .toList();

        List<Result> aligned = new ArrayList<>();
        for (Map<List<Object>, Object> byCategory : values) {
            Result result = new Result();
            for (List<Object> category : kept) {
                List<Object> row = new ArrayList<>();
                row.add(byCategory.get(category));
                row.addAll(category);
                result.addRow(row);
            }
            aligned.add(result);
        }
        return aligned;
    }

    private static Comparator<List<Object>> order(String orderBy, List<Map<List<Object>, Object>> values,
                                                  Set<List<Object>> categories) {
        if (orderBy == null || orderBy.isBlank() || "xaxis".equals(orderBy)) {
            boolean numeric = categories.stream().map(c -> c.get(0)).filter(Objects::nonNull)
                    .allMatch(x -> number(x) != null);
            return numeric
                    ? Comparator.comparing(c -> number(c.get(0)), Comparator.nullsLast(Comparator.naturalOrder()))
                    : Comparator.comparing(c -> Objects.toString(c.get(0), null),
                            Comparator.nullsLast(Comparator.naturalOrder()));
        }

        Map<List<Object>, BigDecimal> sums = new HashMap<>();
        boolean allSeries = Set.of("yaxis", "stacked", "pinned").contains(orderBy);
        for (Map<List<Object>, Object> byCategory : allSeries ? values : values.subList(0, 1)) {
            byCategory.forEach((category, y) -> {
                BigDecimal n = number(y);
                sums.merge(category, n == null ? BigDecimal.ZERO : n, BigDecimal::add);
            });
        }
        Comparator<List<Object>> largestFirst =
                Comparator.comparing((List<Object> c) -> sums.getOrDefault(c, BigDecimal.ZERO)).reversed();
        if ("pinned".equals(orderBy)) {
            return Comparator.comparing((List<Object> c) -> values.get(0).get(c) == null).thenComparing(largestFirst);
        }
        return largestFirst;
    }

    private static BigDecimal number(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
