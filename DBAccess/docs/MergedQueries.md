# Merged queries

When a request has several queries, `StatsServiceImpl` merges them into one SQL statement, so the database is asked once
instead of once per series. The merged result is split back into one result per query.

The queries run one by one instead when:
- they target different profiles
- they have a different number of group-by fields
- the datasource has `supports-cte: false`

Named queries can be merged too. They are assumed to have as many group-by columns as the other queries of the request,
or one when there are only named queries.

## Steps

1. Each query becomes a CTE, `q1` to `qn`, with the columns `(y, x1)`, or `(y, x1, x2)` for two group-by fields. Its own
   `ORDER BY` and `LIMIT` are removed.
2. `keys` collects the x values of all queries, so a category that only one series has still appears.
3. Every `q` is joined to `keys` with `LEFT JOIN ... IS NOT DISTINCT FROM`, which also matches missing (NULL) categories.
4. The result has one row per category: `y1, ..., yn, x1`. The service turns column `yi` and the x columns into the
   result of query `i`. Series without a value for a category get NULL.

The parameters of all queries are bound in query order. The limit is the smallest positive limit of the queries.

## Order

| `orderBy` | Rows are ordered by |
|---|---|
| none, `xaxis` | `x1` |
| `yaxis`, `stacked` | the sum of all series, largest first |
| `pinned` | the categories of the first query, then the rest; each part by the sum of all series, largest first |
| any other value | the first series, largest first. There is no `keys`: the first query keeps its own order and limit, and decides which categories appear |

## Example: two series per year

Query 1 counts all publications per year, query 2 only the open access ones, with `orderBy: xaxis` and a limit of 30.

```sql
WITH q1(y, x1) AS (SELECT COUNT(p0.id), p0.year FROM publications p0 WHERE p0.year<=? GROUP BY p0.year),
     q2(y, x1) AS (SELECT COUNT(p0.id), p0.year FROM publications p0 WHERE p0.year<=? AND p0.access=? GROUP BY p0.year),
     keys AS (SELECT x1 FROM (SELECT x1 FROM q1 UNION ALL SELECT x1 FROM q2) all_keys GROUP BY x1),
     t AS (SELECT keys.x1 AS x1, q1.y AS y1, q2.y AS y2
           FROM keys
           LEFT JOIN q1 ON q1.x1 IS NOT DISTINCT FROM keys.x1
           LEFT JOIN q2 ON q2.x1 IS NOT DISTINCT FROM keys.x1)
SELECT y1, y2, x1 FROM t
ORDER BY x1 LIMIT 30
```

Parameters: `[2023, 2023, 'Open Access']`

## Series that differ in one filter value

Often each series is the same query with another value in one `=` filter on the field it groups by, for example one series
per topic, grouped by topic. These are sent as one query with all the values, and the rows are then spread over the series:

```sql
WITH m(y, x1) AS (SELECT COUNT(p0.id), p0.topic FROM publications p0 WHERE p0.topic IN (?, ?) GROUP BY p0.topic),
     t AS (SELECT MAX(CASE WHEN x1 = ? THEN y END) AS y1,
                  MAX(CASE WHEN x1 = ? THEN y END) AS y2,
                  x1
           FROM m GROUP BY x1)
SELECT y1, y2, x1 FROM t
ORDER BY x1
```

Parameters: `['Health', 'Energy', 'Health', 'Energy']`

This applies to queries with one group-by field that are not named queries, for the orders that use `keys`. Text and whole
number values are supported. `StatsServiceImpl.tryMergeSeries` has the exact conditions.

## Caching

The merged statement, its parameters and the datasource form one cache key. If any of the queries has `useCache: false`,
the merged statement runs without the cache.
