package com.prguard.query;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 값만 다른 SQL 을 같은 쿼리로 묶는다 (PostgreSQL 기준).
 *
 * <p>문자열 · 숫자 · 바인드 자리는 ? 로, 주석 · 공백 · 대소문자 차이는 없앤다. IN 목록의 개수와 같은 모양의 VALUES 줄 수도
 * 데이터 양에 따라 달라지므로 하나로 접는다. 큰따옴표 이름은 대소문자를 가리므로 그대로 둔다.
 * 문법을 검증하는 파서가 아니라 토큰만 읽으므로, 모르는 문법도 예외 없이 있는 그대로 남긴다.
 */
public final class SqlNormalizer {

    /** OTHER = 트랜잭션 · 세션 명령, DDL 등 비용을 세지 않는 문장 */
    public enum Kind { SELECT, INSERT, UPDATE, DELETE, OTHER }

    /**
     * @param sql   정규화한 SQL. 같으면 같은 쿼리로 본다
     * @param table 처음 나오는 대상 테이블. 찾지 못하면 null
     */
    public record Query(String sql, Kind kind, String table) {

        public boolean write() {
            return kind == Kind.INSERT || kind == Kind.UPDATE || kind == Kind.DELETE;
        }
    }

    private static final String VALUE = "?";
    /** 긴 것부터 맞춰 본다 */
    private static final List<String> OPERATORS = List.of("->>", "#>>", "::", "<=", ">=", "<>", "!=", "||", "->", "#>",
            "@>", "<@", "&&", "!~", "~*");
    /** 함수 이름이 아니라서 여는 괄호 앞을 띄우는 단어. 바로 뒤의 - 는 뺄셈이 아니라 음수 부호다 */
    private static final Set<String> KEYWORDS = Set.of("select", "from", "where", "and", "or", "not", "in", "values", "on",
            "using", "as", "join", "set", "by", "having", "limit", "offset", "between", "like", "ilike", "when", "then",
            "else", "case", "returning", "union", "all", "except", "intersect", "with", "exists", "over", "distinct", "is");
    /** from · update 뒤에 와도 테이블이 아닌 단어 (for update of, do update set …) */
    private static final Set<String> NOT_TABLE = Set.of("select", "set", "of", "skip", "nowait", "lateral", "only");

    private SqlNormalizer() {
    }

    public static Query normalize(String sql) {
        List<String> tokens = collapseLists(tokenize(sql == null ? "" : sql));
        while (!tokens.isEmpty() && tokens.get(tokens.size() - 1).equals(";")) {
            tokens.remove(tokens.size() - 1);
        }
        return new Query(render(tokens), kind(tokens), table(tokens));
    }

    // ── 토큰 ─────────────────────────────────────────────────────────

    private static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (s.startsWith("--", i)) {
                int end = s.indexOf('\n', i);
                i = end < 0 ? s.length() : end + 1;
            } else if (s.startsWith("/*", i)) {
                i = skipBlockComment(s, i);
            } else if (c == '\'') {
                i = skipQuoted(s, i, '\'', false);
                out.add(VALUE);
            } else if (c == '"') {
                int end = skipQuoted(s, i, '"', false);
                out.add(s.substring(i, end));
                i = end;
            } else if (c == '$') {
                int end = skipDollar(s, i);
                out.add(end == i + 1 ? "$" : VALUE);
                i = end;
            } else if (digit(s, i) || (c == '.' && digit(s, i + 1))) {
                dropSign(out);
                out.add(VALUE);
                i = skipNumber(s, i);
            } else if (Character.isLetter(c) || c == '_') {
                int end = i + 1;
                while (end < s.length() && (Character.isLetterOrDigit(s.charAt(end)) || s.charAt(end) == '_'
                        || s.charAt(end) == '$')) {
                    end++;
                }
                String word = s.substring(i, end).toLowerCase(Locale.ROOT);
                // E'..' (역슬래시 이스케이프) · B'..' · X'..' · N'..' 는 글자까지 하나의 값
                if (end < s.length() && s.charAt(end) == '\'' && Set.of("e", "b", "x", "n").contains(word)) {
                    end = skipQuoted(s, end, '\'', word.equals("e"));
                    word = VALUE;
                }
                out.add(word);
                i = end;
            } else {
                int at = i;
                String op = OPERATORS.stream().filter(o -> s.startsWith(o, at)).findFirst().orElse(String.valueOf(c));
                out.add(op);
                i += op.length();
            }
        }
        return out;
    }

    private static boolean digit(String s, int i) {
        return i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9';
    }

    /** PostgreSQL 의 블록 주석은 겹칠 수 있다 */
    private static int skipBlockComment(String s, int start) {
        int depth = 1;
        int i = start + 2;
        while (i < s.length() && depth > 0) {
            if (s.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (s.startsWith("*/", i)) {
                depth--;
                i += 2;
            } else {
                i++;
            }
        }
        return i;
    }

    /** 따옴표를 두 번 쓰면 따옴표 한 글자다 */
    private static int skipQuoted(String s, int start, char quote, boolean backslash) {
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (backslash && c == '\\') {
                i += 2;
            } else if (c != quote) {
                i++;
            } else if (i + 1 < s.length() && s.charAt(i + 1) == quote) {
                i += 2;
            } else {
                return i + 1;
            }
        }
        return s.length();
    }

    /** $1 (바인드 자리) 또는 $tag$ … $tag$ (문자열). 둘 다 아니면 한 글자만 넘긴다 */
    private static int skipDollar(String s, int start) {
        int i = start + 1;
        if (digit(s, i)) {
            while (digit(s, i)) {
                i++;
            }
            return i;
        }
        while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) {
            i++;
        }
        if (i >= s.length() || s.charAt(i) != '$') {
            return start + 1;
        }
        String tag = s.substring(start, i + 1);
        int end = s.indexOf(tag, i + 1);
        return end < 0 ? s.length() : end + tag.length();
    }

    private static int skipNumber(String s, int start) {
        int i = start;
        while (digit(s, i) || (i < s.length() && s.charAt(i) == '.')) {
            i++;
        }
        if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            int exp = i + 1;
            if (exp < s.length() && (s.charAt(exp) == '+' || s.charAt(exp) == '-')) {
                exp++;
            }
            if (digit(s, exp)) {
                i = exp;
                while (digit(s, i)) {
                    i++;
                }
            }
        }
        return i;
    }

    /** x = -1 의 부호는 값의 일부, x - 1 의 - 는 연산자 */
    private static void dropSign(List<String> out) {
        int last = out.size() - 1;
        if (last < 1 || !out.get(last).equals("-")) {
            return;
        }
        String before = out.get(last - 1);
        if (KEYWORDS.contains(before) || Set.of("=", "<", ">", "<=", ">=", "<>", "!=", "(", ",", "+", "*", "/")
                .contains(before)) {
            out.remove(last);
        }
    }

    // ── 데이터 양에 따라 달라지는 목록 ───────────────────────────────

    private static List<String> collapseLists(List<String> in) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < in.size()) {
            String token = in.get(i);
            out.add(token);
            i++;
            if (i >= in.size() || !in.get(i).equals("(")) {
                continue;
            }
            if (token.equals("in")) {
                int end = closing(in, i);
                if (end > 0 && in.subList(i + 1, end).stream().allMatch(t -> t.equals(VALUE) || t.equals(","))) {
                    out.addAll(List.of("(", VALUE, ")"));
                    i = end + 1;
                }
            } else if (token.equals("values")) {
                int end = closing(in, i);
                if (end < 0) {
                    continue;
                }
                List<String> row = in.subList(i, end + 1);
                out.addAll(row);
                i = end + 1;
                while (i + row.size() < in.size() && in.get(i).equals(",")
                        && in.subList(i + 1, i + 1 + row.size()).equals(row)) {
                    i += 1 + row.size();
                }
            }
        }
        return out;
    }

    /** open 자리의 여는 괄호와 짝인 닫는 괄호. 없으면 -1 */
    private static int closing(List<String> tokens, int open) {
        int depth = 0;
        for (int i = open; i < tokens.size(); i++) {
            if (tokens.get(i).equals("(")) {
                depth++;
            } else if (tokens.get(i).equals(")") && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    // ── 결과 ─────────────────────────────────────────────────────────

    private static String render(List<String> tokens) {
        StringBuilder sb = new StringBuilder();
        String prev = null;
        for (String t : tokens) {
            if (prev != null && spaced(prev, t)) {
                sb.append(' ');
            }
            sb.append(t);
            prev = t;
        }
        return sb.toString();
    }

    private static boolean spaced(String prev, String next) {
        if (Set.of(",", ")", ".", "::", ";", "]", "[").contains(next) || Set.of("(", ".", "::", "[").contains(prev)) {
            return false;
        }
        boolean name = Character.isLetter(prev.charAt(0)) || prev.charAt(0) == '_' || prev.charAt(0) == '"';
        return !(next.equals("(") && name && !KEYWORDS.contains(prev));
    }

    private static Kind kind(List<String> tokens) {
        String first = tokens.stream().filter(t -> !t.equals("(")).findFirst().orElse("");
        if (!first.equals("with")) {
            return verb(first);
        }
        // WITH: 어느 한 부분이라도 쓰면 쓰기, 아니면 조회. 문장의 동사는 괄호 바로 안이나 닫는 괄호 바로 뒤에 온다
        for (int i = 1; i < tokens.size(); i++) {
            Kind kind = verb(tokens.get(i));
            if (kind != Kind.OTHER && kind != Kind.SELECT && Set.of("(", ")").contains(tokens.get(i - 1))) {
                return kind;
            }
        }
        return Kind.SELECT;
    }

    private static Kind verb(String token) {
        return switch (token) {
            case "select" -> Kind.SELECT;
            case "insert" -> Kind.INSERT;
            case "update", "merge" -> Kind.UPDATE;
            case "delete" -> Kind.DELETE;
            default -> Kind.OTHER;
        };
    }

    private static String table(List<String> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (!Set.of("from", "into", "update").contains(tokens.get(i))) {
                continue;
            }
            int at = tokens.get(i + 1).equals("only") ? i + 2 : i + 1;
            if (at >= tokens.size()) {
                return null;
            }
            String name = tokens.get(at);
            char c = name.charAt(0);
            if (NOT_TABLE.contains(name) || !(Character.isLetter(c) || c == '_' || c == '"')) {
                continue;
            }
            StringBuilder full = new StringBuilder(name);
            while (at + 2 < tokens.size() && tokens.get(at + 1).equals(".")) {
                full.append('.').append(tokens.get(at + 2));
                at += 2;
            }
            return full.toString();
        }
        return null;
    }
}
