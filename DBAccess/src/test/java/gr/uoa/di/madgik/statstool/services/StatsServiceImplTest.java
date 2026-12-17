package gr.uoa.di.madgik.statstool.services;

import gr.uoa.di.madgik.statstool.config.DataSourceProperties;
import gr.uoa.di.madgik.statstool.config.DataSourceProperty;
import gr.uoa.di.madgik.statstool.domain.Filter;
import gr.uoa.di.madgik.statstool.domain.FilterGroup;
import gr.uoa.di.madgik.statstool.domain.Query;
import gr.uoa.di.madgik.statstool.domain.Select;
import gr.uoa.di.madgik.statstool.domain.Result;
import gr.uoa.di.madgik.statstool.domain.TimedResult;
import gr.uoa.di.madgik.statstool.mapping.Mapper;
import gr.uoa.di.madgik.statstool.repositories.NamedQueryRepository;
import gr.uoa.di.madgik.statstool.repositories.StatsCache;
import gr.uoa.di.madgik.statstool.repositories.StatsRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for StatsServiceImpl merge/refactor behavior.
 */
public class StatsServiceImplTest {

    @Mock
    private StatsRepository statsRepository;
    @Mock
    private StatsCache statsCache;
    @Mock
    private NamedQueryRepository namedQueryRepository;
    @Mock
    private Mapper mapper;

    @Mock
    private DataSourceProperties dataSourceProperties;

    @InjectMocks
    private StatsServiceImpl statsService;

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        // No configured datasources by default — supportsCte(...) falls back to its default (true),
        // preserving existing merge behavior for tests that don't care about this setting.
        when(dataSourceProperties.getDataSources()).thenReturn(new ArrayList<>());
    }

    private Query newQuery(String profile, boolean useCache) {
        Query q = new Query();
        q.setProfile(profile);
        q.setUseCache(useCache);
        return q;
    }

    @Test
    void multipleQueriesSameProfile_areMergedWithUnionAll_andOrderByApplied() throws Exception {
        // Arrange two description-based queries with same profile
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        // mapper.map is called with the same orderBy passed to the merged query
        doAnswer(invocation -> {
            List<Object> params = invocation.getArgument(1);
            params.addAll(Arrays.asList(1, "A"));
            return "SELECT ? AS y, ? AS x"; // [y, x]
        }).when(mapper).map(eq(q1), anyList(), eq("xaxis"));

        doAnswer(invocation -> {
            List<Object> params = invocation.getArgument(1);
            params.addAll(Arrays.asList(2, "B"));
            return "SELECT ? AS y, ? AS x";
        }).when(mapper).map(eq(q2), anyList(), eq("xaxis"));

        // Repository returns a simple merged result
        Result merged = new Result();
        merged.setRows(new ArrayList<>());
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        // Act — pass "xaxis" so the merged ORDER BY resolves to the x column
        List<Result> results = statsService.query(Arrays.asList(q1, q2), "xaxis");

        // Assert - two individual results, one per query
        assertEquals(2, results.size());

        // Capture SQL and parameters passed to repository
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<Object>> paramsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String> profileCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository, times(1)).executeQuery(sqlCaptor.capture(), paramsCaptor.capture(), profileCaptor.capture());

        String sql = sqlCaptor.getValue();
        List<Object> params = paramsCaptor.getValue();
        String profile = profileCaptor.getValue();

        // SQL should contain WITH CTEs, a keys CTE joined null-safely, and outer ORDER BY x
        assertTrue(sql.toUpperCase().contains("WITH"), "Expected WITH CTE in merged SQL, got: " + sql);
        assertTrue(sql.toUpperCase().contains("LEFT JOIN"), "Expected LEFT JOIN in merged SQL, got: " + sql);
        assertFalse(sql.toUpperCase().contains("FULL OUTER JOIN"), "Expected no FULL OUTER JOIN in merged SQL, got: " + sql);
        assertTrue(sql.contains("ORDER BY x1"), "Expected ORDER BY x1 in merged SQL, got: " + sql);

        // Multi-column SELECT: y1 and y2 selected together (UNION ALL only appears inside the keys CTE)
        assertTrue(sql.contains("y1"), "Expected y1 column in merged SQL, got: " + sql);
        assertTrue(sql.contains("y2"), "Expected y2 column in merged SQL, got: " + sql);
        assertTrue(sql.contains("SELECT y1, y2, x1 FROM t"), "Expected single multi-column final SELECT, got: " + sql);

        // Parameters must be concatenated in the same order as subqueries
        assertEquals(Arrays.asList(1, "A", 2, "B"), params);

        // Profile should be the profile + ".public"
        assertEquals("p.public", profile);

        // Cache save should be invoked once (since exists=false)
        verify(statsCache, times(1)).save(any(), eq(merged), anyInt(), anyInt());
    }

    @Test
    void multipleQueriesCteUnsupportedDatasource_fallsBackToIndividualExecution() throws Exception {
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        DataSourceProperty ds = new DataSourceProperty();
        ds.setId("p.public");
        ds.setSupportsCte(false);
        when(dataSourceProperties.getDataSources()).thenReturn(Arrays.asList(ds));

        when(mapper.map(eq(q1), anyList(), isNull())).thenReturn("SELECT 1, 'A'");
        when(mapper.map(eq(q2), anyList(), isNull())).thenReturn("SELECT 2, 'B'");

        Result r1 = new Result();
        Result r2 = new Result();
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString()))
                .thenReturn(new TimedResult(r1, 10, 5))
                .thenReturn(new TimedResult(r2, 10, 5));

        List<Result> list = statsService.query(Arrays.asList(q1, q2), null);

        assertEquals(2, list.size());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository, times(2)).executeQuery(sqlCaptor.capture(), anyList(), anyString());
        for (String sql : sqlCaptor.getAllValues()) {
            assertFalse(sql.toUpperCase().contains("WITH"), "Expected no CTE merge, got: " + sql);
        }
    }

    @Test
    void multipleQueriesDifferentProfiles_fallbacksToIndividualExecution() throws Exception {
        Query q1 = newQuery("p1", true);
        Query q2 = newQuery("p2", true);

        // Profile mismatch is detected in the pre-scan before any mapper call is made.
        // runIndividually then calls mapper.map with the provided orderBy for each query.
        when(mapper.map(eq(q1), anyList(), eq("x DESC"))).thenReturn("SELECT 1, 'A'");
        when(mapper.map(eq(q2), anyList(), eq("x DESC"))).thenReturn("SELECT 2, 'B'");

        Result r1 = new Result();
        Result r2 = new Result();
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString()))
                .thenReturn(new TimedResult(r1, 10, 5))
                .thenReturn(new TimedResult(r2, 10, 5));

        List<Result> list = statsService.query(Arrays.asList(q1, q2), "x DESC");

        // Two separate results expected
        assertEquals(2, list.size());
        // Repository should have been called twice (no merging)
        verify(statsRepository, times(2)).executeQuery(anyString(), anyList(), anyString());
    }

    @Test
    void mergedPath_usesCacheWhenAvailable_andSkipsDbCall() throws Exception {
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        // simple subqueries — orderBy=null flows through to mapper
        when(mapper.map(eq(q1), anyList(), isNull())).thenReturn("SELECT 1, 'A'");
        when(mapper.map(eq(q2), anyList(), isNull())).thenReturn("SELECT 2, 'B'");

        // Cache hit for merged key
        Result cached = new Result();
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(cached);

        List<Result> list = statsService.query(Arrays.asList(q1, q2), null);

        // Merged result is split into one Result per query
        assertEquals(2, list.size());

        // No repository call on cache hit
        verify(statsRepository, never()).executeQuery(anyString(), anyList(), anyString());
    }

    @Test
    void mergedPath_stackedOrderBy_generatesCombinedSumAndStripsAllLimits() throws Exception {
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        // For stacked, all CTEs are stripped — mapper is called with "stacked" but the
        // ORDER BY/LIMIT it generates inside each CTE will be removed before execution.
        when(mapper.map(eq(q1), anyList(), eq("stacked"))).thenReturn("SELECT 1, 'A' ORDER BY 1 DESC");
        when(mapper.map(eq(q2), anyList(), eq("stacked"))).thenReturn("SELECT 2, 'B' ORDER BY 1 DESC");

        Result merged = new Result();
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        statsService.query(Arrays.asList(q1, q2), "stacked");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), anyList(), anyString());

        String sql = sqlCaptor.getValue();
        // All CTEs must have no ORDER BY (including q1)
        // Count occurrences: only the outer ORDER BY should remain
        int orderByCount = (sql.toUpperCase().split("ORDER BY", -1).length - 1);
        assertEquals(1, orderByCount, "Expected exactly one ORDER BY (outer), got: " + sql);

        // Outer ORDER BY must be the COALESCE sum expression
        assertTrue(sql.contains("COALESCE(y1,0)+COALESCE(y2,0)"), "Expected stacked sum in ORDER BY, got: " + sql);
        assertTrue(sql.toUpperCase().contains("ORDER BY COALESCE(Y1,0)+COALESCE(Y2,0)"), "Expected stacked ORDER BY, got: " + sql);
    }

    @Test
    void stackedMode_usesKeysCte_toAlignDisjointXaxisValues() throws Exception {
        // Regression: stacked charts whose queries return disjoint x-axis values (e.g. each
        // series filters a different category) previously produced only the categories present in
        // q1. The fix adds a "keys" CTE from UNION ALL of all x columns, and joins every query to
        // it, so all categories appear even when individual queries return non-overlapping x values.
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);
        Query q3 = newQuery("p", true);

        when(mapper.map(eq(q1), anyList(), eq("stacked"))).thenReturn("SELECT 10, 'Open Access'");
        when(mapper.map(eq(q2), anyList(), eq("stacked"))).thenReturn("SELECT 5,  'Embargo'");
        when(mapper.map(eq(q3), anyList(), eq("stacked"))).thenReturn("SELECT 3,  'Restricted'");

        Result merged = new Result();
        merged.setRows(new ArrayList<>());
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        statsService.query(Arrays.asList(q1, q2, q3), "stacked");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), anyList(), anyString());
        String sql = sqlCaptor.getValue();

        // Must contain the keys CTE
        assertTrue(sql.contains("keys AS ("), "Stacked mode must include a 'keys' CTE to collect all x values");
        // keys CTE must union all individual CTEs
        assertTrue(sql.contains("FROM q1") && sql.contains("FROM q2") && sql.contains("FROM q3"),
                "keys CTE must include x values from all CTEs");
        assertTrue(sql.toUpperCase().contains("UNION ALL"), "keys CTE must use UNION ALL to merge x values");
        // Final FROM must drive from keys, not q1
        assertTrue(sql.contains("FROM keys LEFT JOIN q1"), "Final join must drive from keys, not q1");
        assertTrue(sql.contains("LEFT JOIN q2") && sql.contains("LEFT JOIN q3"),
                "All series must be LEFT JOINed to keys");
    }

    @Test
    void xaxisMode_usesKeysCte_soCategoriesOnlyInLaterSeriesAreKept() throws Exception {
        // Regression: orderBy=xaxis used q1 as the x-axis driver, dropping categories that exist
        // only in q2..qn (e.g. 39 FOS categories collapsed to the 35 present in q1).
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        when(mapper.map(eq(q1), anyList(), eq("xaxis"))).thenReturn("SELECT 10, 'A'");
        when(mapper.map(eq(q2), anyList(), eq("xaxis"))).thenReturn("SELECT 5, 'B'");

        Result merged = new Result();
        merged.setRows(new ArrayList<>());
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        statsService.query(Arrays.asList(q1, q2), "xaxis");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), anyList(), anyString());
        String sql = sqlCaptor.getValue();

        assertTrue(sql.contains("keys AS ("), "xaxis mode must build a keys CTE, got: " + sql);
        assertTrue(sql.contains("FROM keys LEFT JOIN q1"), "Final join must drive from keys, got: " + sql);
        assertTrue(sql.contains("ORDER BY x1"), "xaxis must still order by x1, got: " + sql);
    }

    @Test
    void mergedJoins_areNullSafe_soNullCategoryKeepsItsValues() throws Exception {
        // Regression: "LEFT JOIN q ON q.x1 = keys.x1" never matches a NULL x, so the NULL category
        // came back with all-null y values (and sorted last). Joins must use IS NOT DISTINCT FROM.
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        when(mapper.map(eq(q1), anyList(), eq("yaxis"))).thenReturn("SELECT 10, NULL");
        when(mapper.map(eq(q2), anyList(), eq("yaxis"))).thenReturn("SELECT 5, NULL");

        Result merged = new Result();
        merged.setRows(new ArrayList<>());
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        statsService.query(Arrays.asList(q1, q2), "yaxis");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), anyList(), anyString());
        String sql = sqlCaptor.getValue();

        assertTrue(sql.contains("LEFT JOIN q1 ON q1.x1 IS NOT DISTINCT FROM keys.x1"), "got: " + sql);
        assertTrue(sql.contains("LEFT JOIN q2 ON q2.x1 IS NOT DISTINCT FROM keys.x1"), "got: " + sql);
        assertFalse(sql.contains("= keys.x1"), "plain '=' join would drop NULL categories, got: " + sql);
    }

    @Test
    void pinnedMode_usesKeysCte_andOrdersByQ1PresenceFirst() throws Exception {
        // "pinned" mode: q1 contains a fixed reference (e.g. Ireland); q2 contains the rest.
        // The keys CTE guarantees q1's x-values always appear, and the ORDER BY puts rows
        // where y1 IS NOT NULL (q1's entries) before the rest, which are sorted by combined sum DESC.
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        when(mapper.map(eq(q1), anyList(), eq("pinned"))).thenReturn("SELECT 10, 'Ireland'");
        when(mapper.map(eq(q2), anyList(), eq("pinned"))).thenReturn("SELECT 20, 'Germany'");

        Result merged = new Result();
        merged.setRows(new ArrayList<>());
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        statsService.query(Arrays.asList(q1, q2), "pinned");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), anyList(), anyString());
        String sql = sqlCaptor.getValue();

        // Must use keys CTE (stackedOrder=true)
        assertTrue(sql.contains("keys AS ("), "Pinned mode must use keys CTE, got: " + sql);
        assertTrue(sql.toUpperCase().contains("UNION ALL"), "keys CTE must UNION ALL queries, got: " + sql);
        assertTrue(sql.contains("FROM keys LEFT JOIN q1"), "Final join must drive from keys, got: " + sql);

        // ORDER BY must pin y1-present rows first, then sort by sum
        assertTrue(sql.contains("CASE WHEN y1 IS NOT NULL THEN 0 ELSE 1 END"),
                "Pinned mode must pin y1-present rows first, got: " + sql);
        assertTrue(sql.contains("COALESCE(y1,0)+COALESCE(y2,0)"),
                "Pinned mode must sort remainder by combined sum, got: " + sql);
    }

    @Test
    void mergedPath_yaxisOrderBy_usesKeysCteAndCoaclesceSum() throws Exception {
        // yaxis must use the UNION keys CTE so disjoint-series queries all appear on the
        // x-axis. Ordering is by COALESCE sum so each country ranks by its actual value
        // regardless of which series it belongs to (ORDER BY y1 alone would bury countries
        // with NULL y1 at an undefined position).
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        when(mapper.map(eq(q1), anyList(), eq("yaxis"))).thenReturn("SELECT 1, 'A'");
        when(mapper.map(eq(q2), anyList(), eq("yaxis"))).thenReturn("SELECT 2, 'B'");

        Result merged = new Result();
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        statsService.query(Arrays.asList(q1, q2), "yaxis");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), anyList(), anyString());

        String sql = sqlCaptor.getValue();
        assertFalse(sql.contains("ORDER BY yaxis"), "yaxis must not appear literally in merged SQL, got: " + sql);
        // Keys CTE must be present so all x-values from all queries appear
        assertTrue(sql.contains("keys AS ("), "yaxis mode must include a keys CTE, got: " + sql);
        assertTrue(sql.toUpperCase().contains("UNION ALL"), "keys CTE must use UNION ALL, got: " + sql);
        assertTrue(sql.contains("FROM keys LEFT JOIN q1"), "Final join must drive from keys, got: " + sql);
        // Ordering must be COALESCE sum so countries with NULL in one series still rank correctly
        assertTrue(sql.contains("COALESCE(y1,0)+COALESCE(y2,0)"), "yaxis must use COALESCE sum ordering, got: " + sql);
    }

    @Test
    void yaxisMode_usesKeysCte_toAlignDisjointXaxisValues() throws Exception {
        // Regression: a chart with q1=Ireland-only and q2=all-other-countries previously
        // returned only Ireland because q1 drove the x-axis (FROM q1 LEFT JOIN q2). With the
        // fix, yaxis uses the UNION keys CTE so all countries from both queries appear.
        Query q1 = newQuery("p", true);
        Query q2 = newQuery("p", true);

        when(mapper.map(eq(q1), anyList(), eq("yaxis"))).thenReturn("SELECT 100, 'Ireland'");
        when(mapper.map(eq(q2), anyList(), eq("yaxis"))).thenReturn("SELECT 200, 'Germany'");

        Result merged = new Result();
        merged.setRows(new ArrayList<>());
        when(statsCache.isEnabled()).thenReturn(true);
        when(statsCache.get(anyString())).thenReturn(null);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(merged, 10, 5));

        statsService.query(Arrays.asList(q1, q2), "yaxis");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), anyList(), anyString());
        String sql = sqlCaptor.getValue();

        assertTrue(sql.contains("keys AS ("), "keys CTE must be present, got: " + sql);
        assertTrue(sql.contains("FROM q1") && sql.contains("FROM q2"), "keys CTE must reference both CTEs, got: " + sql);
        assertTrue(sql.toUpperCase().contains("UNION ALL"), "keys CTE must UNION ALL queries, got: " + sql);
        assertTrue(sql.contains("FROM keys LEFT JOIN q1"), "Final join must drive from keys, got: " + sql);
        assertTrue(sql.contains("LEFT JOIN q2"), "q2 must be LEFT JOINed, got: " + sql);
        // q1 must not drive — the old broken pattern
        assertFalse(sql.matches("(?s).*FROM q1\\s+LEFT JOIN q2.*"), "q1 must not drive x-axis unilaterally, got: " + sql);
    }

    @Test
    void namedQuery_withoutNamedParameters_usesPositionalParametersUnchanged() throws Exception {
        Query q = newQuery("p", false);
        q.setName("some.named.query");
        q.setParameters(Arrays.asList("value1"));

        when(namedQueryRepository.getQuery("some.named.query"))
                .thenReturn("SELECT * FROM t WHERE col1 = ?");

        Result result = new Result();
        when(statsRepository.executeQuery(anyString(), anyList(), anyString()))
                .thenReturn(new TimedResult(result, 1, 1));

        List<Result> results = statsService.query(Arrays.asList(q));
        assertEquals(1, results.size());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<Object>> paramsCaptor = ArgumentCaptor.forClass(List.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), paramsCaptor.capture(), anyString());

        assertEquals("SELECT * FROM t WHERE col1 = ?", sqlCaptor.getValue());
        assertEquals(Arrays.asList("value1"), paramsCaptor.getValue());
    }

    @Test
    void namedQuery_withNamedParameters_resolvesToPositionalSqlAndExpandsListParams() throws Exception {
        Query q = newQuery("p", false);
        q.setName("some.named.query");
        q.setNamedParameters(Map.of(
                "param1", "value1",
                "param2", Arrays.asList("a", "b", "c")
        ));

        when(namedQueryRepository.getQuery("some.named.query"))
                .thenReturn("SELECT * FROM t WHERE col1 = :param1 AND col2 IN (:param2)");

        Result result = new Result();
        when(statsRepository.executeQuery(anyString(), anyList(), anyString()))
                .thenReturn(new TimedResult(result, 1, 1));

        List<Result> results = statsService.query(Arrays.asList(q));
        assertEquals(1, results.size());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<Object>> paramsCaptor = ArgumentCaptor.forClass(List.class);
        verify(statsRepository).executeQuery(sqlCaptor.capture(), paramsCaptor.capture(), anyString());

        String sql = sqlCaptor.getValue();
        List<Object> params = paramsCaptor.getValue();

        // No named tokens should remain, only positional `?` marks: one for param1, three for the list
        assertFalse(sql.contains(":param1"), "Expected :param1 to be resolved, got: " + sql);
        assertFalse(sql.contains(":param2"), "Expected :param2 to be resolved, got: " + sql);
        assertEquals(4, sql.chars().filter(c -> c == '?').count(), "Expected 4 total placeholders, got: " + sql);

        assertEquals(4, params.size());
        assertEquals("value1", params.get(0));
        assertEquals(Arrays.asList("a", "b", "c"), params.subList(1, 4));
    }

    @Test
    void namedQuery_withBothParametersAndNamedParameters_throws() throws Exception {
        Query q = newQuery("p", false);
        q.setName("some.named.query");
        q.setParameters(Arrays.asList("value1"));
        q.setNamedParameters(Map.of("param1", "value1"));

        when(namedQueryRepository.getQuery("some.named.query"))
                .thenReturn("SELECT * FROM t WHERE col1 = :param1");

        StatsServiceException ex = assertThrows(StatsServiceException.class,
                () -> statsService.query(Arrays.asList(q)));
        assertInstanceOf(NamedParametersValidationException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("both 'parameters' and 'namedParameters'"),
                "Expected conflict message, got: " + ex.getCause().getMessage());
        verify(statsRepository, never()).executeQuery(anyString(), anyList(), anyString());
    }

    @Test
    void namedQuery_withEmptyListNamedParameter_throws() throws Exception {
        Query q = newQuery("p", false);
        q.setName("some.named.query");
        q.setNamedParameters(Map.of("param2", new ArrayList<>()));

        when(namedQueryRepository.getQuery("some.named.query"))
                .thenReturn("SELECT * FROM t WHERE col2 IN (:param2)");

        StatsServiceException ex = assertThrows(StatsServiceException.class,
                () -> statsService.query(Arrays.asList(q)));
        assertInstanceOf(NamedParametersValidationException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("param2"),
                "Expected message to name the empty parameter, got: " + ex.getCause().getMessage());
        verify(statsRepository, never()).executeQuery(anyString(), anyList(), anyString());
    }

    @Test
    void namedQuery_withMissingNamedParameterValue_reportsAllMissingNames() throws Exception {
        Query q = newQuery("p", false);
        q.setName("some.named.query");
        q.setNamedParameters(Map.of("param1", "value1")); // SQL also references :param2 and :param3

        when(namedQueryRepository.getQuery("some.named.query"))
                .thenReturn("SELECT * FROM t WHERE col1 = :param1 AND col2 = :param2 AND col3 = :param3");

        StatsServiceException ex = assertThrows(StatsServiceException.class,
                () -> statsService.query(Arrays.asList(q)));
        assertInstanceOf(NamedParametersValidationException.class, ex.getCause());
        String message = ex.getCause().getMessage();
        assertTrue(message.contains("param2"), "Expected missing param2 to be named, got: " + message);
        assertTrue(message.contains("param3"), "Expected missing param3 to be named, got: " + message);
        assertFalse(message.contains("param1"), "param1 was supplied and should not be reported missing, got: " + message);
        verify(statsRepository, never()).executeQuery(anyString(), anyList(), anyString());
    }

    @Test
    void namedQuery_withUnreferencedNamedParameter_throws() throws Exception {
        Query q = newQuery("p", false);
        q.setName("some.named.query");
        q.setNamedParameters(Map.of("param1", "value1", "param2", "value2")); // SQL only references :param1

        when(namedQueryRepository.getQuery("some.named.query"))
                .thenReturn("SELECT * FROM t WHERE col1 = :param1");

        StatsServiceException ex = assertThrows(StatsServiceException.class,
                () -> statsService.query(Arrays.asList(q)));
        assertInstanceOf(NamedParametersValidationException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("param2"),
                "Expected unreferenced param2 to be named, got: " + ex.getCause().getMessage());
        verify(statsRepository, never()).executeQuery(anyString(), anyList(), anyString());
    }

    @Test
    void namedQuery_withCommentContainingColonToken_isNotTreatedAsRequiredParameter() throws Exception {
        Query q = newQuery("p", false);
        q.setName("some.named.query");
        q.setNamedParameters(Map.of("param1", "value1"));

        when(namedQueryRepository.getQuery("some.named.query"))
                .thenReturn("SELECT * FROM t -- filter by :notAParam later\n" +
                        "WHERE col1 = :param1 /* also mentions :stillNotAParam here */");

        Result result = new Result();
        when(statsRepository.executeQuery(anyString(), anyList(), anyString()))
                .thenReturn(new TimedResult(result, 1, 1));

        List<Result> results = statsService.query(Arrays.asList(q));
        assertEquals(1, results.size());

        ArgumentCaptor<List<Object>> paramsCaptor = ArgumentCaptor.forClass(List.class);
        verify(statsRepository).executeQuery(anyString(), paramsCaptor.capture(), anyString());
        assertEquals(Arrays.asList("value1"), paramsCaptor.getValue());
    }

    // ---- R2: series that differ only in one equality filter on the group-by field -> one query + pivot ----

    private static final String TOPIC = "result.result_topics.topic";

    /** One series: count results of a type, grouped by topic, filtered on one topic. */
    private Query topicSeries(String topic) {
        Query q = newQuery("p", true);
        q.setEntity("result");
        q.setLimit(30);
        q.setSelect(Arrays.asList(new Select("result", "count", 1), new Select(TOPIC, null, 2)));
        q.setFilters(new ArrayList<>(Arrays.asList(new FilterGroup(new ArrayList<>(Arrays.asList(
                new Filter("result.type", "=", List.of("publication"), null),
                new Filter(TOPIC, "=", List.of(topic), null))), "AND"))));
        return q;
    }

    /** Fake mapper: writes the topic filter as =? or IN (?, ...) the way SqlQueryTree does. */
    private void stubTopicMapper() {
        doAnswer(inv -> {
            Query q = inv.getArgument(0);
            List<Object> params = inv.getArgument(1);
            StringBuilder where = new StringBuilder();
            for (FilterGroup g : q.getFilters()) {
                for (Filter f : g.getGroupFilters()) {
                    String col = f.getField().equals(TOPIC) ? "dj1.t1_topic" : "r0." + f.getField().substring(f.getField().lastIndexOf('.') + 1);
                    if (where.length() > 0) where.append(" AND ");
                    where.append(col).append(f.getValues().size() == 1 ? "=?" : " IN (" + String.join(", ", java.util.Collections.nCopies(f.getValues().size(), "?")) + ")");
                    params.addAll(f.getValues());
                }
            }
            return "SELECT COUNT(DISTINCT r0.id), dj1.t1_topic FROM result r0 JOIN (SELECT DISTINCT t1.id AS k, t1.topic AS t1_topic FROM result_topics t1) dj1 ON r0.id=dj1.k WHERE "
                    + where + " GROUP BY dj1.t1_topic ORDER BY dj1.t1_topic LIMIT 30;";
        }).when(mapper).map(any(Query.class), anyList(), any());
    }

    private String runMerged(List<Query> qs, String orderBy, Result dbResult, List<Object> paramsOut) throws Exception {
        stubTopicMapper();
        when(statsCache.isEnabled()).thenReturn(false);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(dbResult, 1, 0));
        statsService.query(qs, orderBy);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<Object>> params = ArgumentCaptor.forClass(List.class);
        verify(statsRepository, times(1)).executeQuery(sql.capture(), params.capture(), anyString());
        if (paramsOut != null) paramsOut.addAll(params.getValue());
        return sql.getValue();
    }

    private static Result emptyResult() {
        Result r = new Result();
        r.setRows(new ArrayList<>());
        return r;
    }

    @Test
    void r2_seriesDifferingInGroupByFilter_mergedWithPivot() throws Exception {
        Result db = new Result();
        db.setRows(new ArrayList<>(Arrays.asList(
                Arrays.asList(5L, null, null, "1. No poverty"),
                Arrays.asList(null, null, 7L, "3. Good health"))));
        stubTopicMapper();
        when(statsCache.isEnabled()).thenReturn(false);
        when(statsRepository.executeQuery(anyString(), anyList(), anyString())).thenReturn(new TimedResult(db, 1, 0));

        List<Result> out = statsService.query(Arrays.asList(
                topicSeries("1. No poverty"), topicSeries("2. Zero hunger"), topicSeries("3. Good health")), "xaxis");

        ArgumentCaptor<String> sqlC = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<Object>> parC = ArgumentCaptor.forClass(List.class);
        verify(statsRepository, times(1)).executeQuery(sqlC.capture(), parC.capture(), eq("p.public"));
        String sql = sqlC.getValue();
        assertTrue(sql.startsWith("WITH m(y, x1) AS (SELECT COUNT(DISTINCT r0.id), dj1.t1_topic FROM "), sql);
        assertTrue(sql.contains("dj1.t1_topic IN (?, ?, ?) GROUP BY dj1.t1_topic)"), "IN list, inner ORDER BY/LIMIT stripped: " + sql);
        assertTrue(sql.contains("t AS (SELECT MAX(CASE WHEN x1 = ? THEN y END) AS y1, MAX(CASE WHEN x1 = ? THEN y END) AS y2, "
                + "MAX(CASE WHEN x1 = ? THEN y END) AS y3, x1 FROM m GROUP BY x1) SELECT y1, y2, y3, x1 FROM t ORDER BY x1 LIMIT 30"), sql);
        assertFalse(sql.contains("keys AS"), sql);
        assertEquals(Arrays.asList("publication", "1. No poverty", "2. Zero hunger", "3. Good health",
                "1. No poverty", "2. Zero hunger", "3. Good health"), parC.getValue());

        // split into one result per series, same shape as the keys-CTE path
        assertEquals(3, out.size());
        assertEquals(Arrays.asList(5L, "1. No poverty"), out.get(0).getRows().get(0));
        assertEquals(Arrays.asList(null, "3. Good health"), out.get(0).getRows().get(1));
        assertEquals(Arrays.asList(7L, "3. Good health"), out.get(2).getRows().get(1));
    }

    @Test
    void r2_orderByNullOrStacked_merged() throws Exception {
        String sql = runMerged(Arrays.asList(topicSeries("A"), topicSeries("B")), null, emptyResult(), null);
        assertTrue(sql.startsWith("WITH m(y, x1) AS ("), sql);
        assertTrue(sql.endsWith("FROM t ORDER BY x1 LIMIT 30"), sql);

        reset(statsRepository);
        sql = runMerged(Arrays.asList(topicSeries("A"), topicSeries("B")), "stacked", emptyResult(), null);
        assertTrue(sql.startsWith("WITH m(y, x1) AS ("), sql);
        assertTrue(sql.endsWith("ORDER BY COALESCE(y1,0)+COALESCE(y2,0) DESC LIMIT 30"), sql);
    }

    @Test
    void r2_nonStackedOrder_notMerged() throws Exception {
        String sql = runMerged(Arrays.asList(topicSeries("A"), topicSeries("B")), "count DESC", emptyResult(), null);
        assertFalse(sql.contains("MAX(CASE"), sql);
        assertTrue(sql.contains("q2(y, x1) AS"), sql);
    }

    @Test
    void r2_seriesDifferingInTwoFilters_notMerged() throws Exception {
        Query b = topicSeries("B");
        b.getFilters().get(0).getGroupFilters().set(0, new Filter("result.type", "=", List.of("dataset"), null));
        String sql = runMerged(Arrays.asList(topicSeries("A"), b), "xaxis", emptyResult(), null);
        assertFalse(sql.contains("MAX(CASE"), sql);
    }

    @Test
    void r2_differingFilterNotOnGroupByField_notMerged() throws Exception {
        Query a = topicSeries("A"), b = topicSeries("A");
        a.getFilters().get(0).getGroupFilters().set(0, new Filter("result.type", "=", List.of("publication"), null));
        b.getFilters().get(0).getGroupFilters().set(0, new Filter("result.type", "=", List.of("dataset"), null));
        String sql = runMerged(Arrays.asList(a, b), "xaxis", emptyResult(), null);
        assertFalse(sql.contains("MAX(CASE"), sql);
    }

    @Test
    void r2_orGroup_notMerged() throws Exception {
        Query a = topicSeries("A"), b = topicSeries("B");
        a.getFilters().get(0).setOp("OR");
        b.getFilters().get(0).setOp("OR");
        String sql = runMerged(Arrays.asList(a, b), "xaxis", emptyResult(), null);
        assertFalse(sql.contains("MAX(CASE"), sql);
    }

    @Test
    void r2_namedQueryInList_notMerged() throws Exception {
        Query named = newQuery("p", true);
        named.setName("some.named.query");
        named.setParameters(new ArrayList<>(List.of("B")));
        when(namedQueryRepository.getQuery("some.named.query")).thenReturn("SELECT y, x FROM s WHERE x=?");
        String sql = runMerged(Arrays.asList(topicSeries("A"), named), "xaxis", emptyResult(), null);
        assertFalse(sql.contains("MAX(CASE"), sql);
    }

    @Test
    void r2_differentLimits_notMerged() throws Exception {
        Query a = topicSeries("A"), b = topicSeries("B");
        b.setLimit(10);
        String sql = runMerged(Arrays.asList(a, b), "xaxis", emptyResult(), null);
        assertFalse(sql.contains("MAX(CASE"), sql);
    }

    // ---- limits on a datasource without CTEs -------------------------------------------------

    /** Runs two series on a datasource without CTEs; the mapper writes the query's limit, if any, into the SQL. */
    private List<Result> runWithoutCte(String orderBy, int limit1, int limit2, Result r1, Result r2) throws Exception {
        DataSourceProperty ds = new DataSourceProperty();
        ds.setId("p.public");
        ds.setSupportsCte(false);
        when(dataSourceProperties.getDataSources()).thenReturn(List.of(ds));
        when(mapper.map(any(), anyList(), any())).thenAnswer(inv -> {
            Query q = inv.getArgument(0);
            return "SELECT " + q.getEntity() + (q.getLimit() > 0 ? " LIMIT " + q.getLimit() : "");
        });
        when(statsRepository.executeQuery(startsWith("SELECT s1"), anyList(), eq("p.public")))
                .thenReturn(new TimedResult(r1, 1, 1));
        when(statsRepository.executeQuery(startsWith("SELECT s2"), anyList(), eq("p.public")))
                .thenReturn(new TimedResult(r2, 1, 1));
        Query q1 = newQuery("p", false), q2 = newQuery("p", false);
        q1.setEntity("s1");
        q1.setLimit(limit1);
        q2.setEntity("s2");
        q2.setLimit(limit2);
        List<Result> results = statsService.query(List.of(q1, q2), orderBy);
        assertEquals(limit1, q1.getLimit(), "the request must not be modified");
        return results;
    }

    private static Result rows(Object... yx) {
        Result r = new Result();
        for (int i = 0; i < yx.length; i += 2) r.addRow(Arrays.asList(yx[i], yx[i + 1]));
        return r;
    }

    private void verifySql(String... sqls) throws Exception {
        for (String sql : sqls) verify(statsRepository).executeQuery(eq(sql), anyList(), anyString());
        verifyNoMoreInteractions(statsRepository);
    }

    @Test
    void withoutCte_limitAppliesToTheChart_andKeptCategoriesHaveAllTheirValues() throws Exception {
        List<Result> results = runWithoutCte("yaxis", 2, 3,
                rows("50", "2020", "40", "2021", "1", "2019"),
                rows("45", "2019", "30", "2020", "20", "2021"));

        verifySql("SELECT s1", "SELECT s2");
        // sums: 2020 = 80, 2021 = 60, 2019 = 46
        assertEquals(rows("50", "2020", "40", "2021").getRows(), results.get(0).getRows());
        assertEquals(rows("30", "2020", "20", "2021").getRows(), results.get(1).getRows());
    }

    @Test
    void withoutCte_firstSeriesDefinesCategoriesForOtherOrders_andKeepsItsLimit() throws Exception {
        List<Result> results = runWithoutCte("other", 2, 2,
                rows("5", "a", "4", "b"), rows("90", "z", "3", "b"));

        verifySql("SELECT s1 LIMIT 2", "SELECT s2");
        assertEquals(rows("5", "a", "4", "b").getRows(), results.get(0).getRows());
        assertEquals(rows(null, "a", "3", "b").getRows(), results.get(1).getRows());
    }

    @Test
    void withoutCte_withoutLimits_resultsAreReturnedAsTheyAre() throws Exception {
        Result r1 = rows("1", "a"), r2 = rows("2", "b");
        List<Result> results = runWithoutCte("xaxis", 0, 0, r1, r2);

        verifySql("SELECT s1", "SELECT s2");
        assertSame(r1, results.get(0));
        assertSame(r2, results.get(1));
    }

    @Test
    void withoutCte_rowsWithAnotherShape_useTheQueriesOwnLimits() throws Exception {
        Result single = new Result();
        single.addRow(List.of("7"));
        List<Result> results = runWithoutCte("xaxis", 5, 5, single, rows("2", "b"));

        verifySql("SELECT s1", "SELECT s2", "SELECT s1 LIMIT 5", "SELECT s2 LIMIT 5");
        assertSame(single, results.get(0));
    }
}
