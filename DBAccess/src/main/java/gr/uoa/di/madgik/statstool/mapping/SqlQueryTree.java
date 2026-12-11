package gr.uoa.di.madgik.statstool.mapping;

import gr.uoa.di.madgik.statstool.domain.Filter;
import gr.uoa.di.madgik.statstool.domain.FilterGroup;
import gr.uoa.di.madgik.statstool.domain.Query;
import gr.uoa.di.madgik.statstool.domain.Select;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.*;

public class SqlQueryTree {
    private static final Logger log = LogManager.getLogger(SqlQueryTree.class);

    private final Node root;
    private int count;
    private final int limit;
    private final List<FilterGroup> filterGroups = new ArrayList<>();

    // Key column of the root entity (profile "key"); used to merge OR branches that start from
    // different root columns into one semi-join. null = unknown.
    private final String rootKey;

    // True when rootKey is unique in the root table (profile entity flag "uniqueKey").
    // Enables rule R1: COUNT(root.key) instead of COUNT(DISTINCT root.key) when no join can repeat a root row.
    private final boolean rootKeyUnique;

    public SqlQueryTree(Query query) {
        this(query, null);
    }

    public SqlQueryTree(Query query, String rootKey) {
        this(query, rootKey, false);
    }

    public SqlQueryTree(Query query, String rootKey, boolean rootKeyUnique) {
        this.rootKey = rootKey;
        this.rootKeyUnique = rootKeyUnique && rootKey != null;
        this.root = new Node();
        this.root.table = query.getEntity();
        this.root.alias = query.getEntity().charAt(0) + Integer.toString(this.count);
        this.count++;
        for (Select select : query.getSelect()) {
            addSelect(select);
        }
        for (FilterGroup filterGroup: query.getFilters()) {
            List<Filter> filters = new ArrayList<>();
            // Do NOT mutate the join tree with filter paths; keep filters as-is for EXISTS subqueries
            for (Filter filter : filterGroup.getGroupFilters()) {
                filters.add(filter);
            }
            filterGroups.add(new FilterGroup(filters, filterGroup.getOp()));
        }
        this.limit = query.getLimit();
    }

    private static class Node {
        String table;
        String alias;
        // Parent linkage to reconstruct path for subqueries
        Node parent;
        String parentJoinFrom; // column in parent used in join
        String parentJoinTo;   // column in this node used in join
        //final List<Filter> filters = new ArrayList<>();
        final List<Select> selects = new ArrayList<>();
        final HashMap<String, Edge> children = new HashMap<>();
    }

    private static class Edge {
        final String from;
        final String to;
        final Node node;

        Edge(String from, String to, Node node) {
            this.from = from;
            this.to = to;
            this.node = node;
        }
    }

    private static class OrderedSelect {
        final int order;
        final String select;

        OrderedSelect(int order, String select) {
            this.order = order;
            this.select = select;
        }
    }

    private Node addEdge(Node parent, String from, String to) {
        String fromTable = from.substring(0, from.indexOf("("));
        String fromField = from.substring(from.indexOf("(") + 1, from.indexOf(")"));

        String toTable = to.substring(to.indexOf(")") + 1);
        String toField = to.substring(1, to.indexOf(")"));

        if (parent == null) {
            parent = new Node();
            parent.table = fromTable;
            parent.alias = fromTable.charAt(0) + Integer.toString(this.count);
            this.count++;
        }

        Edge toEdge = parent.children.get(toTable);
        if (toEdge == null) {
            Node toNode = new Node();
            toNode.table = toTable;
            toNode.alias = toTable.charAt(0) + Integer.toString(this.count);
            this.count++;
            // link parent and join columns for backtracking
            toNode.parent = parent;
            toNode.parentJoinFrom = fromField;
            toNode.parentJoinTo = toField;
            toEdge = new Edge(fromField, toField, toNode);
            parent.children.put(toTable, toEdge);
        }
        return toEdge.node;
    }

    private Filter addFilter(Filter filter) {
        Node parent = this.root;
        List<String> fldPath = new ArrayList<>(Arrays.asList(filter.getField().split("\\.")));
        for (int i = 0; i < fldPath.size() - 2; i++) {
            String from;
            String to;
            if (i == 0) {
                from = fldPath.get(i);
            } else {
                from = fldPath.get(i).substring(fldPath.get(i).indexOf(")") + 1);
            }
            if (fldPath.get(i + 1).endsWith(")")) {
                to = fldPath.get(i + 1).substring(0, fldPath.get(i + 1).lastIndexOf("("));
            } else {
                to = fldPath.get(i + 1);
            }
            parent = addEdge(parent, from, to);
        }
        String field = fldPath.get(fldPath.size() - 1);
        return new Filter(parent.alias + "." + field, filter.getType(), filter.getValues(), filter.getDatatype());
    }

    private void addSelect(Select select) {
        Node parent = this.root;
        List<String> fldPath = new ArrayList<>(Arrays.asList(select.getField().split("\\.")));
        for (int i = 0; i < fldPath.size() - 2; i++) {
            String from;
            String to;
            if (i == 0) {
                from = fldPath.get(i);
            } else {
                from = fldPath.get(i).substring(fldPath.get(i).indexOf(")") + 1);
            }
            if (fldPath.get(i + 1).endsWith(")")) {
                to = fldPath.get(i + 1).substring(0, fldPath.get(i + 1).lastIndexOf("("));
            } else {
                to = fldPath.get(i + 1);
            }
            parent = addEdge(parent, from, to);
        }
        String field = fldPath.get(fldPath.size() - 1);
        parent.selects.add(new Select(parent.alias + "." + field, select.getAggregate(), select.getOrder()));
    }

    public String makeQuery(List<Object> parameters, String orderBy) {
        // Build projected select expressions, using JOINs to derived tables for non-root fields (Impala compatible)
        Stack<Node> stack = new Stack<>();
        List<String> seen = new ArrayList<>();
        List<OrderedSelect> selects = new ArrayList<>();
        List<String> group = new ArrayList<>();
        // Non-root non-aggregate selects: use direct JOIN (preserves multi-valued relationships for GROUP BY)
        Map<Node, List<Select>> nonRootDirectSelects = new LinkedHashMap<>();
        // Non-root aggregate selects: use derived LEFT JOIN subquery (Impala compat for scalar aggs)
        Map<Node, List<Select>> nonRootSelects = new LinkedHashMap<>();
        // Map select order -> outer expression placeholder to preserve original ordering
        Map<Integer, String> outerExprByOrder = new HashMap<>();

        // R1: the outer FROM holds only the root table when no non-root node has a select (such a select
        // becomes a JOIN or a derived LEFT JOIN, both of which can repeat root rows). Filters never add a
        // join to the outer FROM (they are semi-joins on the root), so each root row is seen once and, with
        // a unique key, COUNT(DISTINCT key) = COUNT(key).
        boolean rootRowsUnique = this.rootKeyUnique && !hasNonRootSelect(this.root);
        String rootKeyRef = this.root.alias + "." + this.rootKey;

        stack.push(this.root);
        while (!stack.empty()) {
            Node nd = stack.pop();
            if (!seen.contains(nd.alias)) {
                for (Select select : nd.selects) {
                    if (nd == this.root) {
                        // root field/aggregation
                        String expr = select.getField();
                        if (select.getAggregate() == null) {
                            selects.add(new OrderedSelect(select.getOrder(), expr));
                            group.add(expr);
                        } else {
                            String agg = select.getAggregate();
                            if ("count".equals(agg) && rootRowsUnique && rootKeyRef.equals(expr)) {
                                log.debug("R1: COUNT({}) without DISTINCT on {}", expr, this.root.table);
                                selects.add(new OrderedSelect(select.getOrder(), "COUNT(" + expr + ")"));
                            } else if ("count".equals(agg)) {
                                selects.add(new OrderedSelect(select.getOrder(), "COUNT(DISTINCT " + expr + ")"));
                            } else {
                                selects.add(new OrderedSelect(select.getOrder(), agg + "(" + expr + ")"));
                            }
                        }
                    } else if (select.getAggregate() == null) {
                        // Non-root non-aggregate: direct JOIN, column used in SELECT and GROUP BY
                        nonRootDirectSelects.computeIfAbsent(nd, k -> new ArrayList<>()).add(select);
                    } else {
                        // Non-root aggregate: derived LEFT JOIN subquery (Impala compat)
                        nonRootSelects.computeIfAbsent(nd, k -> new ArrayList<>()).add(select);
                    }
                }
                seen.add(nd.alias);
            }
            for (Map.Entry<String, Edge> entry : nd.children.entrySet()) {
                if (!seen.contains(entry.getValue().node.alias)) {
                    stack.push(entry.getValue().node);
                }
            }
        }

        // Direct JOINs for non-root non-aggregate selects (GROUP BY columns).
        // Map table name → direct-join alias so AND filters on the same path skip EXISTS and apply inline.
        // This ensures e.g. "datasource.type != 'Other'" is applied as WHERE d1.type != 'Other' rather than
        // EXISTS(...type != 'Other'), which would still allow 'Other' rows through the GROUP BY.
        Set<Node> directJoinedNodes = new LinkedHashSet<>();   // parents before children
        Map<String, String> directJoinTableToAlias = new LinkedHashMap<>();
        for (Map.Entry<Node, List<Select>> e : nonRootDirectSelects.entrySet()) {
            List<Node> path = new ArrayList<>();
            Node cur = e.getKey();
            while (cur != null && cur != this.root) {
                path.add(cur);
                cur = cur.parent;
            }
            Collections.reverse(path);
            for (Node node : path) {
                if (directJoinedNodes.add(node)) {
                    directJoinTableToAlias.put(node.table, node.alias);
                }
            }
        }

        // A joined path can hold several rows per root row with the same grouped values (a project has one
        // project_classification row per programme code, so 1-3 rows per level1; a result has one
        // result_organization row per organisation, so several rows per country). The plain JOINs then repeat
        // the root row. COUNT(DISTINCT), MIN and MAX do not change with repeated rows; any other aggregate does
        // (SUM inflated, AVG weighted by the repeats). Non-root aggregates are combined in the outer query
        // (SUM/MIN/MAX(dN.cK), SUM/COUNT for avg), and sums are affected whatever their own function is. In that case each path from the
        // root is joined as ONE subquery, SELECT DISTINCT <first join key>, <columns the query uses> FROM <path>
        // WHERE <its AND filters>, so a root row meets exactly one row per distinct combination of grouped values.
        boolean dedupe = !directJoinedNodes.isEmpty()
                && (!nonRootSelects.isEmpty() || this.root.selects.stream()
                        .anyMatch(sel -> sel.getAggregate() != null && !isRepeatInsensitive(sel.getAggregate())));
        Map<String, String> aliasToDerived = new HashMap<>();   // node alias -> alias of its path subquery
        Map<Node, List<Node>> pathNodes = new LinkedHashMap<>(); // first node of a path -> nodes of the path
        if (dedupe) {
            for (Node node : directJoinedNodes) {
                Node top = node;
                while (top.parent != this.root) top = top.parent;
                pathNodes.computeIfAbsent(top, k -> new ArrayList<>()).add(node);
            }
            int i = 0;
            for (Map.Entry<Node, List<Node>> e : pathNodes.entrySet()) {
                String dj = "dj" + (++i);   // node aliases are one letter + digits, so "djN" cannot collide
                for (Node n : e.getValue()) aliasToDerived.put(n.alias, dj);
            }
        }
        // Outer reference to column col of joined alias a: a.col, or djN.a_col when a is inside a path subquery
        java.util.function.BinaryOperator<String> joinedColRef = (a, col) ->
                aliasToDerived.containsKey(a) ? aliasToDerived.get(a) + "." + a + "_" + col : a + "." + col;

        for (Map.Entry<Node, List<Select>> e : nonRootDirectSelects.entrySet()) {
            for (Select s : e.getValue()) {
                String f = s.getField();
                String ref = joinedColRef.apply(f.substring(0, f.indexOf(".")), f.substring(f.indexOf(".") + 1));
                selects.add(new OrderedSelect(s.getOrder(), ref));
                if (!group.contains(ref)) group.add(ref);
            }
        }

        // Filters are mapped before the JOINs are written: with dedupe, AND filters on a joined alias move inside
        // its path subquery (filtering first and joining after gives the same rows as joining and then filtering),
        // and their parameters come first, as the JOINs precede WHERE. Predicates of OR groups stay in WHERE.
        Map<String, List<String>> pushedPreds = dedupe ? new HashMap<>() : null;
        Map<String, List<Object>> pushedParams = dedupe ? new HashMap<>() : null;
        Map<String, Set<String>> inlineCols = new HashMap<>();
        List<Object> whereParams = new ArrayList<>();
        List<String> op = new ArrayList<>();
        List<List<String>> allTheFilters = mapFilters(filterGroups, whereParams, op, directJoinTableToAlias,
                pushedPreds, pushedParams, inlineCols, joinedColRef);

        StringBuilder directJoins = new StringBuilder();
        if (!dedupe) {
            for (Node node : directJoinedNodes) {
                directJoins.append("JOIN ").append(node.table).append(" ").append(node.alias)
                           .append(" ON ").append(node.parent.alias).append(".").append(node.parentJoinFrom)
                           .append("=").append(node.alias).append(".").append(node.parentJoinTo)
                           .append(" ");
            }
        } else {
            for (Map.Entry<Node, List<Node>> e : pathNodes.entrySet()) {
                Node top = e.getKey();
                String dj = aliasToDerived.get(top.alias);
                StringBuilder sub = new StringBuilder("(SELECT DISTINCT ");
                sub.append(top.alias).append(".").append(top.parentJoinTo).append(" AS k");
                for (Node n : e.getValue()) {
                    Set<String> cols = new LinkedHashSet<>();
                    for (Select s : nonRootDirectSelects.getOrDefault(n, Collections.emptyList())) {
                        cols.add(s.getField().substring(s.getField().indexOf(".") + 1));
                    }
                    cols.addAll(inlineCols.getOrDefault(n.alias, Collections.emptySet()));
                    for (String c : cols) {
                        sub.append(", ").append(n.alias).append(".").append(c).append(" AS ").append(n.alias).append("_").append(c);
                    }
                }
                sub.append(" FROM ").append(top.table).append(" ").append(top.alias);
                List<String> preds = new ArrayList<>();
                for (Node n : e.getValue()) {
                    if (n != top) {
                        sub.append(" JOIN ").append(n.table).append(" ").append(n.alias)
                           .append(" ON ").append(n.parent.alias).append(".").append(n.parentJoinFrom)
                           .append("=").append(n.alias).append(".").append(n.parentJoinTo);
                    }
                    preds.addAll(pushedPreds.getOrDefault(n.alias, Collections.emptyList()));
                    parameters.addAll(pushedParams.getOrDefault(n.alias, Collections.emptyList()));
                }
                if (!preds.isEmpty()) sub.append(" WHERE ").append(String.join(" AND ", preds));
                sub.append(")");
                directJoins.append("JOIN ").append(sub).append(" ").append(dj)
                           .append(" ON ").append(this.root.alias).append(".").append(top.parentJoinFrom)
                           .append("=").append(dj).append(".k ");
            }
        }
        parameters.addAll(whereParams);

        // Build derived subqueries and map their columns to select orders
        StringBuilder joins = new StringBuilder();
        int derivedIdx = 0;
        // Track metadata for outer phase
        Set<Integer> derivedNonAggOrders = new HashSet<>();
        Map<Integer, String> derivedAggByOrder = new HashMap<>();
        boolean anyAggregate = selects.stream().anyMatch(os -> os.select.toUpperCase(Locale.ROOT).contains("(") && !os.select.matches("\\s*\\w+\\.\\w+\\s*"));

        for (Map.Entry<Node, List<Select>> e : nonRootSelects.entrySet()) {
            Node nd = e.getKey();
            List<Select> sels = e.getValue();
            // Reconstruct path from this node back to root
            List<Node> path = new ArrayList<>();
            Node cur = nd;
            while (cur != null && cur != this.root) {
                path.add(cur);
                cur = cur.parent;
            }
            Collections.reverse(path);
            if (path.isEmpty()) continue; // safety

            Node firstNode = path.get(0);
            String dAlias = "d" + (++derivedIdx);

            // Build stable, numeric aliases per subquery path to avoid collisions and reserved words
            Map<Node, String> subAliases = new LinkedHashMap<>();
            for (int i = 0; i < path.size(); i++) {
                subAliases.put(path.get(i), "t" + (i + 1));
            }
            String firstAlias = subAliases.get(firstNode);

            StringBuilder sub = new StringBuilder();
            sub.append("SELECT ");
            // key on child side
            sub.append(firstAlias).append(".").append(firstNode.parentJoinTo).append(" AS k");

            for (Select s : sels) {
                String targetCol = s.getField().substring(s.getField().indexOf(".") + 1);
                String agg = s.getAggregate();
                String usedAgg = (agg == null) ? "MIN" : ("count".equals(agg) ? "COUNT(DISTINCT" : agg.toUpperCase());
                String tAliasForNode = subAliases.get(nd);
                sub.append(", ");
                String col = tAliasForNode + "." + targetCol;
                if (agg == null) {
                    sub.append(usedAgg).append("(").append(col).append(")");
                } else if ("count".equals(agg)) {
                    sub.append("COUNT(DISTINCT ").append(col).append(")");
                } else if (isAvg(agg)) {
                    // AVG cannot be rebuilt from per-key averages: carry SUM and COUNT, divide in the outer query
                    sub.append("SUM(").append(col).append(")");
                } else {
                    sub.append(usedAgg).append("(").append(col).append(")");
                }
                sub.append(" AS c").append(s.getOrder());
                if (agg != null && isAvg(agg)) {
                    sub.append(", COUNT(").append(col).append(") AS c").append(s.getOrder()).append("_n");
                }
                // map outer expression for this select order
                String outerCol = dAlias + ".c" + s.getOrder();
                outerExprByOrder.put(s.getOrder(), outerCol);
                if (agg == null) {
                    derivedNonAggOrders.add(s.getOrder());
                } else {
                    derivedAggByOrder.put(s.getOrder(), agg);
                    anyAggregate = true;
                }
            }

            // FROM and JOIN chain inside subquery
            sub.append(" FROM ").append(firstNode.table).append(" ").append(firstAlias).append(" ");
            String prevAlias = firstAlias;
            for (int i = 1; i < path.size(); i++) {
                Node node = path.get(i);
                String curAlias2 = subAliases.get(node);
                sub.append("JOIN ").append(node.table).append(" ").append(curAlias2).append(" ON ")
                   .append(prevAlias).append(".").append(node.parentJoinFrom)
                   .append("=")
                   .append(curAlias2).append(".").append(node.parentJoinTo).append(" ");
                prevAlias = curAlias2;
            }
            sub.append(" GROUP BY ").append(firstAlias).append(".").append(firstNode.parentJoinTo);

            // LEFT JOIN derived subquery to root
            String rootAlias = this.root.alias;
            String on = rootAlias + "." + firstNode.parentJoinFrom + "=" + dAlias + ".k";
            joins.append(" LEFT JOIN (").append(sub).append(") ").append(dAlias).append(" ON ").append(on).append(" ");
        }

        // If we have aggregates and also plain non-root selections, group by those derived columns
        boolean needGroupByDerived = anyAggregate && !derivedNonAggOrders.isEmpty();

        // Prepare final SELECT list preserving original order
        if (!outerExprByOrder.isEmpty()) {
            for (Map.Entry<Integer, String> ent : outerExprByOrder.entrySet()) {
                int ord = ent.getKey();
                String colRef = ent.getValue();
                boolean isDerivedGroupingCol = derivedNonAggOrders.contains(ord);
                if (isDerivedGroupingCol && needGroupByDerived) {
                    selects.add(new OrderedSelect(ord, colRef));
                    if (!group.contains(colRef)) group.add(colRef);
                } else if (derivedAggByOrder.containsKey(ord)) {
                    // The subquery holds one value per root key; combine those values with the matching function
                    selects.add(new OrderedSelect(ord, outerAggregate(derivedAggByOrder.get(ord), colRef)));
                } else {
                    // If outer query performs GROUP BY, aggregate derived columns to satisfy SQL engines like Impala
                    String outerExpr = group.isEmpty() && !needGroupByDerived ? colRef : "SUM(" + colRef + ")";
                    selects.add(new OrderedSelect(ord, outerExpr));
                }
            }
        }

        StringBuilder query = new StringBuilder("SELECT ");
        boolean first = true;
        selects.sort(Comparator.comparingInt(o -> o.order));
        for (OrderedSelect select : selects) {
            if (first) {
                query.append(select.select);
                first = false;
            } else {
                query.append(", ").append(select.select);
            }
        }
        // Main FROM on root table, then direct JOINs (non-agg non-root), then derived LEFT JOINs (agg non-root)
        query.append(" FROM ").append(this.root.table).append(" ").append(this.root.alias).append(" ");
        query.append(directJoins);
        query.append(joins);

        if (!allTheFilters.isEmpty()) {
            query.append("WHERE ");
            first = true;
            int group_id = 0;
            for (List<String> filterGroup : allTheFilters) {
                if (first) {
                    first = false;
                } else {
                    query.append(" AND ");
                }
                boolean first_filter = true;
                for (String filter : filterGroup) {
                    if (first_filter && filterGroup.size() > 1) {
                        query.append("(");
                        first_filter = false;
                    } else if (filterGroup.size() > 1) {
                        query.append(" ").append(op.get(group_id)).append(" ");
                    }
                    query.append(filter);
                }
                if (filterGroup.size() > 1) {
                    query.append(")");
                }
                group_id++;
            }
        }
        if(!group.isEmpty()) {
            query.append(" GROUP BY ");
            first = true;
            for (String gp : group) {
                if (first) {
                    query.append(gp);
                    first = false;
                } else {
                    query.append(", ").append(gp);
                }
            }

            query.append(" ORDER BY ");

            if (orderBy == null || orderBy.equals("xaxis")) {
                first = true;
                for (String gp : group) {
                    if (first) {
                        query.append(gp);
                        first = false;
                    } else {
                        query.append(", ").append(gp);
                    }
                }
            } else {
                // Order by the first non-grouping (aggregate) expression descending
                String aggExpr = selects.stream()
                        .filter(os -> !group.contains(os.select))
                        .findFirst()
                        .map(os -> os.select)
                        .orElse(selects.get(0).select);
                query.append(aggExpr).append(" DESC");
            }
        }

        if(limit != 0) {
            query.append(" LIMIT ").append(limit);
        }
        query.append(";");

        return query.toString();
    }

    /**
     * @param pushedPreds  when not null, AND-group predicates that reference only one directly joined alias are
     *                     collected here (alias → predicates) instead of the WHERE clause, with their bound
     *                     parameters in {@code pushedParams}; the caller puts them inside that table's subquery
     * @param inlineCols   filled with alias → columns of directly joined aliases that stay referenced in WHERE
     * @param colRef       outer reference of (joined alias, column); differs from alias.column when the alias is
     *                     inside a path subquery
     */
    private List<List<String>> mapFilters(List<FilterGroup> filterGroups, List<Object> parameters, List<String> op,
                                          Map<String, String> directJoinTableToAlias,
                                          Map<String, List<String>> pushedPreds,
                                          Map<String, List<Object>> pushedParams,
                                          Map<String, Set<String>> inlineCols,
                                          java.util.function.BinaryOperator<String> colRef) {
        List<List<String>> mappedFilters = new ArrayList<>();
        for (FilterGroup filterGroup : filterGroups) {
            List<String> groupFilters = new ArrayList<>();

            // Helper to build predicate for a qualified column and bind params
            java.util.function.BiFunction<String, Filter, String> buildPredicate = (qualifiedCol, f) -> {
                String ph = placeholder(f.getDatatype());
                switch (f.getType()) {
                    case "=":
                    case "!=": {
                        List<String> vals = f.getValues();
                        if (vals.size() == 1) {
                            parameters.add(mapType(vals.get(0), f.getDatatype()));
                            return qualifiedCol + f.getType() + ph;
                        }
                        // Multiple values: use IN / NOT IN
                        String placeholder = "(" + String.join(", ", Collections.nCopies(vals.size(), ph)) + ")";
                        for (String value : vals) {
                            parameters.add(mapType(value, f.getDatatype()));
                        }
                        return qualifiedCol + ("!=".equals(f.getType()) ? " NOT IN " : " IN ") + placeholder;
                    }
                    case "in":
                    case "not_in": {
                        // Explicit set membership: always emit IN / NOT IN, regardless of value count
                        List<String> vals = f.getValues();
                        String placeholder = "(" + String.join(", ", Collections.nCopies(vals.size(), ph)) + ")";
                        for (String value : vals) {
                            parameters.add(mapType(value, f.getDatatype()));
                        }
                        return qualifiedCol + ("not_in".equals(f.getType()) ? " NOT IN " : " IN ") + placeholder;
                    }
                    case ">":
                    case ">=":
                    case "<":
                    case "<=":
                        parameters.add(mapType(f.getValues().get(0), f.getDatatype()));
                        return qualifiedCol + f.getType() + ph;
                    case "between":
                        parameters.add(mapType(f.getValues().get(0), f.getDatatype()));
                        parameters.add(mapType(f.getValues().get(1), f.getDatatype()));
                        return qualifiedCol + " BETWEEN " + ph + " AND " + ph;
                    case "contains":
                        parameters.add(mapType(f.getValues().get(0).toLowerCase(), f.getDatatype()));
                        return "lower(" + qualifiedCol + ") LIKE CONCAT('%', ?, '%')";
                    case "starts_with":
                        parameters.add(mapType(f.getValues().get(0).toLowerCase(), f.getDatatype()));
                        return "lower(" + qualifiedCol + ") LIKE CONCAT(?, '%')";
                    case "ends_with":
                        parameters.add(mapType(f.getValues().get(0).toLowerCase(), f.getDatatype()));
                        return "lower(" + qualifiedCol + ") LIKE CONCAT('%', ?)";
                    case "is_null":
                        return qualifiedCol + " IS NULL";
                    case "is_not_null":
                        return qualifiedCol + " IS NOT NULL";
                }
                return null;
            };

            if ("OR".equalsIgnoreCase(filterGroup.getOp())) {
                // Rewrite OR of (possibly) subqueries into one EXISTS with UNION ALL of rid values.
                // Root-level filters (no hops) are collected as simple predicates and combined with OR.
                // Hop-based filters with a single branch use a direct correlated EXISTS (no derived table).
                // Hop branches grouped by the root column their first hop starts from: branches that
                // start from different root columns (e.g. project.id -> project_organizations.id and
                // project.funder -> funder.name) need separate "root.<col> IN (...)" semi-joins.
                // Each branch: [fromClause, firstHopTable, predicate, fromField, toField].
                Map<String, List<String[]>> hopBranchesByField = new LinkedHashMap<>();
                Map<String[], List<Object>> branchParams = new IdentityHashMap<>();
                List<String> rootOrPredicates = new ArrayList<>();
                List<Object> rootOrParams = new ArrayList<>();
                // Predicates are emitted in a different order than the filters arrive (root predicates
                // first, then the semi-joins per root column), so bind parameters per predicate and
                // append them below in emission order.
                final int paramBase = parameters.size();

                for (Filter filter : filterGroup.getGroupFilters()) {
                    // Parse the encoded path
                    List<String> fldPath = new ArrayList<>(Arrays.asList(filter.getField().split("\\.")));
                    class Hop { String fromTable; String fromField; String toTable; String toField; }
                    List<Hop> hops = new ArrayList<>();
                    for (int i = 0; i < fldPath.size() - 2; i++) {
                        String from;
                        String to;
                        if (i == 0) {
                            from = fldPath.get(i);
                        } else {
                            from = fldPath.get(i).substring(fldPath.get(i).indexOf(")") + 1);
                        }
                        if (fldPath.get(i + 1).endsWith(")")) {
                            to = fldPath.get(i + 1).substring(0, fldPath.get(i + 1).lastIndexOf("("));
                        } else {
                            to = fldPath.get(i + 1);
                        }
                        Hop h = new Hop();
                        h.fromTable = from.substring(0, from.indexOf("("));
                        h.fromField = from.substring(from.indexOf("(") + 1, from.indexOf(")"));
                        h.toTable = to.substring(to.indexOf(")") + 1);
                        h.toField = to.substring(1, to.indexOf(")"));
                        hops.add(h);
                    }
                    String targetColumn = fldPath.get(fldPath.size() - 1);

                    if (hops.isEmpty()) {
                        // Root-level: emit a plain predicate to be combined with OR — no EXISTS needed
                        String qualifiedCol = this.root.alias + "." + targetColumn;
                        String pred = buildPredicate.apply(qualifiedCol, filter);
                        List<Object> p = takeParams(parameters, paramBase);
                        if (pred != null) {
                            rootOrPredicates.add(pred);
                            rootOrParams.addAll(p);
                        }
                    } else {
                        // If the last hop's target table is directly joined (it is a GROUP BY SELECT column),
                        // apply the predicate inline on that alias — same reasoning as the AND branch:
                        // EXISTS(...col=X) on a directly-joined table still passes rows through the JOIN that
                        // don't satisfy the predicate, causing wrong rows in the GROUP BY output.
                        Hop lastHop = hops.get(hops.size() - 1);
                        String directAlias = directJoinTableToAlias.get(lastHop.toTable);
                        if (directAlias != null) {
                            String qualifiedCol = colRef.apply(directAlias, targetColumn);
                            inlineCols.computeIfAbsent(directAlias, k -> new LinkedHashSet<>()).add(targetColumn);
                            String pred = buildPredicate.apply(qualifiedCol, filter);
                            List<Object> p = takeParams(parameters, paramBase);
                            if (pred != null) {
                                rootOrPredicates.add(pred);
                                rootOrParams.addAll(p);
                            }
                        } else {
                            Hop h0 = hops.get(0);
                            String lastAlias = "s" + (hops.size() - 1);
                            // Build the FROM/JOIN chain (shared by both single-branch and UNION ALL forms)
                            StringBuilder fromClause = new StringBuilder();
                            fromClause.append(h0.toTable).append(" s0 ");
                            for (int i = 1; i < hops.size(); i++) {
                                Hop hi = hops.get(i);
                                String prevAlias = "s" + (i - 1);
                                String curAlias = "s" + i;
                                fromClause.append("JOIN ")
                                          .append(hi.toTable).append(" ").append(curAlias)
                                          .append(" ON ")
                                          .append(prevAlias).append(".").append(hi.fromField)
                                          .append("=")
                                          .append(curAlias).append(".").append(hi.toField)
                                          .append(" ");
                            }
                            String qualifiedCol = lastAlias + "." + targetColumn;
                            String pred = buildPredicate.apply(qualifiedCol, filter);
                            List<Object> p = takeParams(parameters, paramBase);
                            if (pred != null) {
                                String[] branch = {fromClause.toString(), h0.toTable, pred, h0.fromField, h0.toField};
                                hopBranchesByField.computeIfAbsent(h0.fromField, k -> new ArrayList<>()).add(branch);
                                branchParams.put(branch, p);
                            }
                        }
                    }
                }

                if (!rootOrPredicates.isEmpty()) {
                    groupFilters.add("(" + String.join(" OR ", rootOrPredicates) + ")");
                    parameters.addAll(rootOrParams);
                }
                // The group's parts are combined with OR by the caller (op of this group).
                if (hopBranchesByField.size() > 1 && rootKey != null) {
                    // Branches start from different root columns. Impala rejects subqueries inside OR,
                    // so keep a single semi-join on the root key: branches that start from another
                    // column are mapped back to the key through the root table.
                    List<String> unionBranches = new ArrayList<>();
                    for (Map.Entry<String, List<String[]>> e : hopBranchesByField.entrySet()) {
                        for (String[] m : e.getValue()) {
                            if (e.getKey().equals(rootKey)) {
                                unionBranches.add("SELECT s0." + m[4] + " AS rid FROM " + m[0] + "WHERE s0." + m[4] + " IS NOT NULL AND " + m[2]);
                            } else {
                                String rest = m[0].substring((m[1] + " s0 ").length());
                                unionBranches.add("SELECT rx." + rootKey + " AS rid FROM " + this.root.table + " rx JOIN " + m[1]
                                        + " s0 ON rx." + e.getKey() + "=s0." + m[4] + " " + rest + "WHERE " + m[2]);
                            }
                            parameters.addAll(branchParams.get(m));
                        }
                    }
                    groupFilters.add(this.root.alias + "." + rootKey + " IN (SELECT u.rid FROM (" + String.join(" UNION ALL ", unionBranches) + ") u)");
                } else {
                    // One root column (the usual case), or root key unknown: one semi-join per column.
                    for (Map.Entry<String, List<String[]>> e : hopBranchesByField.entrySet()) {
                        List<String[]> branches = e.getValue();
                        if (branches.size() == 1) {
                            // Single hop branch: non-correlated semi-join — Impala evaluates as hash join
                            String[] m = branches.get(0);
                            // m[3]=fromField on root alias, m[4]=toField on subquery table, m[0]=FROM chain, m[2]=predicate
                            groupFilters.add(this.root.alias + "." + m[3] + " IN (SELECT DISTINCT s0." + m[4] + " FROM " + m[0] + "WHERE s0." + m[4] + " IS NOT NULL AND " + m[2] + ")");
                        } else {
                            // Multi-branch: non-correlated IN over UNION ALL — hash join on Impala.
                            // IS NOT NULL guard ensures IN semantics match EXISTS when FK can be null.
                            List<String> unionBranches = new ArrayList<>();
                            for (String[] m : branches) {
                                unionBranches.add("SELECT s0." + m[4] + " AS rid FROM " + m[0] + "WHERE s0." + m[4] + " IS NOT NULL AND " + m[2]);
                            }
                            groupFilters.add(this.root.alias + "." + e.getKey() + " IN (SELECT u.rid FROM (" + String.join(" UNION ALL ", unionBranches) + ") u)");
                        }
                        for (String[] m : branches) parameters.addAll(branchParams.get(m));
                    }
                }
            } else {
                // Default behavior (mostly AND): build simple predicates or EXISTS per filter
                for (Filter filter : filterGroup.getGroupFilters()) {
                    // Parse the path produced by SqlQueryBuilder.mapField(), which encodes joins as: FromTable(from_col).(to_col)ToTable....target_col
                    List<String> fldPath = new ArrayList<>(Arrays.asList(filter.getField().split("\\.")));
                    // Build hop list
                    class Hop { String fromTable; String fromField; String toTable; String toField; }
                    List<Hop> hops = new ArrayList<>();
                    for (int i = 0; i < fldPath.size() - 2; i++) {
                        String from;
                        String to;
                        if (i == 0) {
                            from = fldPath.get(i);
                        } else {
                            from = fldPath.get(i).substring(fldPath.get(i).indexOf(")") + 1);
                        }
                        if (fldPath.get(i + 1).endsWith(")")) {
                            to = fldPath.get(i + 1).substring(0, fldPath.get(i + 1).lastIndexOf("("));
                        } else {
                            to = fldPath.get(i + 1);
                        }
                        Hop h = new Hop();
                        h.fromTable = from.substring(0, from.indexOf("("));
                        h.fromField = from.substring(from.indexOf("(") + 1, from.indexOf(")"));
                        h.toTable = to.substring(to.indexOf(")") + 1);
                        h.toField = to.substring(1, to.indexOf(")"));
                        hops.add(h);
                    }
                    String targetColumn = fldPath.get(fldPath.size() - 1);

                    if (hops.isEmpty()) {
                        // Root-level field: simple predicate on root alias
                        String qualifiedCol = this.root.alias + "." + targetColumn;
                        String predicate = buildPredicate.apply(qualifiedCol, filter);
                        if (predicate != null) groupFilters.add(predicate);
                    } else {
                        // If the filter's final target table is already directly JOINed (because it is
                        // also a GROUP BY SELECT field), apply the predicate inline on that alias instead
                        // of EXISTS. EXISTS(...col != 'X') is always TRUE if any row doesn't match, so
                        // excluded values would still appear in the GROUP BY via the direct JOIN.
                        // This applies regardless of the number of hops — only the final table matters.
                        Hop lastHop = hops.get(hops.size() - 1);
                        String directAlias = directJoinTableToAlias.get(lastHop.toTable);
                        if (directAlias != null) {
                            String qualifiedCol = directAlias + "." + targetColumn;
                            int base = parameters.size();
                            String pred = buildPredicate.apply(qualifiedCol, filter);
                            if (pred != null) {
                                if (pushedPreds != null) {
                                    pushedPreds.computeIfAbsent(directAlias, k -> new ArrayList<>()).add(pred);
                                    pushedParams.computeIfAbsent(directAlias, k -> new ArrayList<>()).addAll(takeParams(parameters, base));
                                } else {
                                    inlineCols.computeIfAbsent(directAlias, k -> new LinkedHashSet<>()).add(targetColumn);
                                    groupFilters.add(pred);
                                }
                            }
                        } else {
                            // If the filter path goes through a directly-joined table before reaching
                            // a non-joined one (e.g. result→datasource→organization where datasource
                            // is directly joined), start the EXISTS from that alias rather than
                            // creating a fresh alias from root. This ensures the EXISTS is anchored
                            // to the same JOIN used in the GROUP BY.
                            int cutoff = -1;
                            String cutoffAlias = null;
                            for (int i = 0; i < hops.size() - 1; i++) {
                                String a = directJoinTableToAlias.get(hops.get(i).toTable);
                                if (a != null) { cutoff = i; cutoffAlias = a; } else break;
                            }

                            int firstIdx = cutoff + 1;
                            Hop firstHop = hops.get(firstIdx);
                            // Non-correlated semi-join: root.fromField IN (SELECT DISTINCT s0.toField FROM ... WHERE pred)
                            // Impala evaluates as hash join; avoids per-row correlated EXISTS scan.
                            String corrBase = (cutoff >= 0) ? cutoffAlias : this.root.alias;
                            StringBuilder semi = new StringBuilder();
                            semi.append(corrBase).append(".").append(firstHop.fromField)
                                .append(" IN (SELECT DISTINCT s0.").append(firstHop.toField)
                                .append(" FROM ").append(firstHop.toTable).append(" s0 ");
                            for (int i = firstIdx + 1; i < hops.size(); i++) {
                                Hop hi = hops.get(i);
                                String prevAlias = "s" + (i - firstIdx - 1);
                                String curAlias  = "s" + (i - firstIdx);
                                semi.append("JOIN ")
                                    .append(hi.toTable).append(" ").append(curAlias)
                                    .append(" ON ")
                                    .append(prevAlias).append(".").append(hi.fromField)
                                    .append("=")
                                    .append(curAlias).append(".").append(hi.toField)
                                    .append(" ");
                            }
                            String lastAlias = "s" + (hops.size() - firstIdx - 1);
                            String qualifiedCol = lastAlias + "." + targetColumn;
                            int base = parameters.size();
                            String pred = buildPredicate.apply(qualifiedCol, filter);
                            // IS NOT NULL guard: prevents NOT IN from returning no rows when subquery has NULLs
                            semi.append("WHERE s0.").append(firstHop.toField).append(" IS NOT NULL");
                            if (pred != null) semi.append(" AND ").append(pred);
                            semi.append(")");
                            if (cutoff >= 0 && pushedPreds != null) {
                                // anchored on a directly joined alias only: filter that table inside its subquery
                                pushedPreds.computeIfAbsent(cutoffAlias, k -> new ArrayList<>()).add(semi.toString());
                                pushedParams.computeIfAbsent(cutoffAlias, k -> new ArrayList<>()).addAll(takeParams(parameters, base));
                            } else {
                                groupFilters.add(semi.toString());
                            }
                        }
                    }
                }
            }

            if (!groupFilters.isEmpty()) {
                mappedFilters.add(groupFilters);
                op.add(filterGroup.getOp());
            }
        }
        return mappedFilters;
    }

    /** True if any node below {@code nd} carries a select (it would be joined into the outer query). */
    private static boolean hasNonRootSelect(Node nd) {
        for (Edge e : nd.children.values()) {
            if (!e.node.selects.isEmpty() || hasNonRootSelect(e.node)) return true;
        }
        return false;
    }

    static boolean isAvg(String aggregate) {
        return "avg".equals(aggregate.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Outer expression over a derived column that holds one pre-aggregated value per root key.
     * sum and count add up (count is COUNT(DISTINCT) per key), min and max take the min/max of the per-key values,
     * avg divides the summed SUM by the summed COUNT (the subquery adds the _n column), so it is the average over
     * the related rows. Other functions (stddev, ...) are applied to the per-key values: exact when each root row
     * has one related row, which is the case for the per-result indicator tables.
     */
    static String outerAggregate(String aggregate, String colRef) {
        String a = aggregate.trim().toLowerCase(Locale.ROOT);
        switch (a) {
            case "sum": case "count": return "SUM(" + colRef + ")";
            case "min": return "MIN(" + colRef + ")";
            case "max": return "MAX(" + colRef + ")";
            case "avg": return "CAST(SUM(" + colRef + ") AS DOUBLE) / NULLIF(SUM(" + colRef + "_n), 0)";
            default: return a.toUpperCase(Locale.ROOT) + "(" + colRef + ")";
        }
    }

    /** Aggregates whose result does not change when input rows are repeated ("count" is generated as COUNT(DISTINCT)). */
    static boolean isRepeatInsensitive(String aggregate) {
        String a = aggregate.trim().toLowerCase(Locale.ROOT);
        return a.equals("count") || a.equals("min") || a.equals("max");
    }

    /** Removes and returns the parameters bound after position {@code base}. */
    private static List<Object> takeParams(List<Object> parameters, int base) {
        List<Object> tail = parameters.subList(base, parameters.size());
        List<Object> taken = new ArrayList<>(tail);
        tail.clear();
        return taken;
    }

    /**
     * Placeholder for a filter value. double/number fields may be DECIMAL(p,s), DOUBLE or BIGINT
     * columns; the explicit cast gives the parameter one type that both drivers bind from a Number.
     */
    static String placeholder(String datatype) {
        return "double".equals(datatype) || "number".equals(datatype) ? "CAST(? AS DOUBLE)" : "?";
    }

    private Object mapType(String value, String datatype) {
        switch (datatype) {
            case "text":
            case "date":
                return value;
            case "int":
                return Integer.parseInt(value);
            case "float":
                return Float.parseFloat(value);
            case "bigint":
                return Long.parseLong(value.trim());
            case "double":
            case "number":
                // Exact numeric literal; Hive JDBC (Impala) inlines it as-is. The placeholder is
                // CAST(? AS DOUBLE) (see placeholder()), so Arrow Flight SQL (DuckDB) binds it as
                // DOUBLE whatever the column type: bound as String it failed, and a BigDecimal bound
                // straight to a DECIMAL column must match the column's scale.
                return new java.math.BigDecimal(value.trim());
            case "boolean":
            case "bool":
                // Bind a real Boolean: drivers with typed parameters (Arrow Flight SQL / DuckDB)
                // reject Integer/String for BOOLEAN columns. Accept 1/0 too, as chart JSONs send them.
                return parseBoolean(value);
            default:
                return value;
        }
    }

    static Boolean parseBoolean(String value) {
        switch (value.trim().toLowerCase()) {
            case "true": case "1": case "t": case "yes": case "y":
                return Boolean.TRUE;
            case "false": case "0": case "f": case "no": case "n":
                return Boolean.FALSE;
            default:
                throw new IllegalArgumentException("Not a boolean value: '" + value + "'");
        }
    }

}

