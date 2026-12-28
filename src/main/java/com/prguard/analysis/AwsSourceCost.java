package com.prguard.analysis;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prguard.workspace.Checkout;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Compare SDK call sites in the two immutable worktrees, without executing PR code. */
public final class AwsSourceCost {
    private AwsSourceCost() {}
    private static final Map<String, Map<String,String>> SERVICES = catalog();
    private static Map<String, Map<String,String>> catalog() {
        try (var stream = AwsSourceCost.class.getResourceAsStream("/aws-operations.json")) {
            Map<String,List<String>> raw = new ObjectMapper().readValue(stream, new TypeReference<>() {});
            Map<String,Map<String,String>> result = new HashMap<>();
            raw.forEach((service, operations) -> {
                Map<String,String> names = new HashMap<>();
                operations.forEach(op -> names.put(normalize(op), op));
                result.put(normalize(service), names);
            });
            return result;
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }
    private static String normalize(String s) { return s.replaceAll("[-_]", "").toLowerCase(Locale.ROOT); }
    public record Row(String service, String operation, long before, long after, List<String> evidence,
                      Double usdPerMillion, String priceUrl, String unit) {}
    public record Report(List<Row> rows, List<String> notes, Long monthlyRuns) {}
    private record Profile(Long monthlyRuns, Map<String,Double> usdPerMillionRequests) {}
    private static Profile profile(Path base, List<String> notes) {
        Path path = base.resolve(".prguard/aws-cost-profile.json");
        if (!Files.exists(path)) return new Profile(null,Map.of());
        try {
            if (!path.toRealPath().startsWith(base.toRealPath()) || Files.size(path) > 65536)
                throw new IOException("invalid profile");
            var profile = new ObjectMapper().readValue(path.toFile(), Profile.class);
            if (profile.monthlyRuns != null && (profile.monthlyRuns <= 0 || profile.monthlyRuns > 1000000000000L))
                throw new IOException("invalid volume");
            var rates = profile.usdPerMillionRequests == null ? Map.<String,Double>of() : profile.usdPerMillionRequests;
            if (rates.values().stream().anyMatch(v -> v == null || !Double.isFinite(v) || v < 0))
                throw new IOException("invalid rate");
            notes.add("기준 커밋의 .prguard/aws-cost-profile.json에서 월 실행량 또는 호출 단가를 읽었습니다.");
            return new Profile(profile.monthlyRuns, rates);
        } catch (IOException | IllegalArgumentException e) {
            notes.add("기준 커밋의 AWS 비용 프로필을 읽지 못해 기본 가정을 사용했습니다.");
            return new Profile(null, Map.of());
        }
    }
    record Key(String service, String operation) implements Comparable<Key> {
        public int compareTo(Key k) {
            int order = service.compareTo(k.service);
            return order == 0 ? operation.compareTo(k.operation) : order;
        }
    }
    private static final Pattern TOKENS = Pattern.compile(
        "(?s:/\\*.*?\\*/|\"\"\".*?\"\"\"|'''.*?''')|//[^\\n]*|#[^\\n]*|(?:\"(?:\\\\.|[^\"\\\\])*+\"|'(?:\\\\.|[^'\\\\])*+'|`(?:\\\\.|[^`\\\\])*+`)|[\\w$]+|[^\\s]");
    private record Token(String value, int line) {}
    private static List<Token> tokens(String source) {
        List<Token> out = new ArrayList<>();
        Matcher m = TOKENS.matcher(source);
        int line = 1, offset = 0;
        while (m.find()) {
            while (offset < m.start()) if (source.charAt(offset++) == '\n') line++;
            String s = m.group();
            if (!s.startsWith("//") && !s.startsWith("#") && !s.startsWith("/*")) out.add(new Token(s,line));
        }
        return out;
    }
    private static String at(List<Token> t, int i) { return i < 0 || i >= t.size() ? "" : t.get(i).value(); }
    private static String literal(String s) {
        return s.length() >= 2 && (s.startsWith("'") || s.startsWith("\"")) ? s.substring(1,s.length()-1) : "";
    }
    private static Map<Key,List<String>> scan(Path root, String name) throws IOException {
        Map<Key,List<String>> calls = new TreeMap<>();
        Path path = root.resolve(name).normalize();
        if (!path.startsWith(root) || !path.toRealPath().startsWith(root.toRealPath()) || Files.size(path)>1_000_000)
            throw new IOException("unreadable");
        List<Token> t = tokens(Files.readString(path));
        Map<String,String> types = new HashMap<>(), clients = new HashMap<>(), commands = new HashMap<>();
        Set<String> boto = new HashSet<>();
        for (int i=0; i<t.size(); i++) {
            String s = at(t,i);
            if (s.equals("import") && at(t,i+1).equals("boto3"))
                boto.add(at(t,i+2).equals("as") ? at(t,i+3) : "boto3");
            if (s.equals("services") && at(t,i-2).equals("awssdk") && at(t,i+1).equals(".")) {
                String service = normalize(at(t,i+2)), type = at(t,i+4);
                if (type.endsWith("Client") && SERVICES.containsKey(service)) types.put(type,service);
            }
            String module = literal(s);
            if (module.startsWith("@aws-sdk/client-") && at(t,i-1).equals("from") && at(t,i-2).equals("}")) {
                String service = normalize(module.substring(16));
                if (!SERVICES.containsKey(service)) continue;
                for (int j=i-3; j>=0 && !at(t,j).equals("{") && !at(t,j).equals(";"); j--) {
                    String original=at(t,j), local=at(t,j+1).equals("as") ? at(t,j+2) : original;
                    if (original.endsWith("Client")) types.put(local,service);
                    if (original.endsWith("Command"))
                        commands.put(local,service + "/" + original.substring(0,original.length()-7));
                }
            }
        }
        for (int i=0;i<t.size();i++) {
            String s=at(t,i);
            if (types.containsKey(s)) {
                if (at(t,i+1).matches("[A-Za-z_$][\\w$]*")) clients.put(at(t,i+1),types.get(s));
                if (at(t,i-1).equals("=") && at(t,i+1).equals(".")
                        && Set.of("builder","create").contains(at(t,i+2))) clients.put(at(t,i-2),types.get(s));
                if (at(t,i-1).equals("new") && at(t,i-2).equals("=")) clients.put(at(t,i-3),types.get(s));
            }
            if (boto.contains(s) && at(t,i+1).equals(".") && at(t,i+2).equals("client") && at(t,i+3).equals("(")) {
                String service=normalize(literal(at(t,i+4)));
                if (SERVICES.containsKey(service) && at(t,i-1).equals("=")) clients.put(at(t,i-2),service);
                if (at(t,i+5).equals(")") && at(t,i+6).equals(".") && at(t,i+8).equals("("))
                    add(calls,service,at(t,i+7),name,t.get(i).line());
            }
            if (clients.containsKey(s) && at(t,i+1).equals(".") && at(t,i+3).equals("(")) {
                String service=clients.get(s), op=at(t,i+2);
                if (op.equals("send") && at(t,i+4).equals("new") && commands.containsKey(at(t,i+5))) {
                    String[] command=commands.get(at(t,i+5)).split("/");
                    if (command[0].equals(service)) op=command[1];
                }
                add(calls, service,op,name,t.get(i).line());
            }
        }
        return calls;
    }
    private static void add(Map<Key,List<String>> calls,String service,String op,String name,int line) {
        String canonical = SERVICES.getOrDefault(service,Map.of()).get(normalize(op));
        if (canonical != null) calls.computeIfAbsent(new Key(service,canonical),k -> new ArrayList<>()).add(name+":"+line);
    }
    public static Row row(String service,String op,long before,long after,List<String> evidence,String unit) {
        return new Row(service,op,before,after,evidence,null,null,unit);
    }
    private static boolean supported(String path) { return path.matches(".*\\.(py|[cm]?[jt]sx?|java)"); }
    public static Report compare(Checkout checkout,List<ChangedFile> files) {
        List<String> notes=new ArrayList<>();
        Map<Key,List<String>> base=new TreeMap<>(),head=new TreeMap<>();
        if (checkout==null) return new Report(List.of(),List.of("커밋 소스를 읽지 못했습니다."),null);
        var profile = profile(checkout.baseDir(),notes);
        for (var f: files) {
            String old=f.previousFilename()==null ? f.filename() : f.previousFilename();
            try {
                var a=!f.status().equals("added") && supported(old) ? scan(checkout.baseDir(),old) : Map.<Key,List<String>>of();
                var b=!f.removed() && supported(f.filename()) ? scan(checkout.headDir(),f.filename()) : Map.<Key,List<String>>of();
                a.forEach((k,v)->base.computeIfAbsent(k,ignored->new ArrayList<>()).addAll(v));
                b.forEach((k,v)->head.computeIfAbsent(k,ignored->new ArrayList<>()).addAll(v));
            } catch(IOException | InvalidPathException e) { notes.add(f.filename()+" 비교 생략"); }
        }
        Set<Key> keys=new TreeSet<>(base.keySet()); keys.addAll(head.keySet());
        List<Row> rows=new ArrayList<>();
        for (var k:keys) {
            var a=base.getOrDefault(k,List.of()); var b=head.getOrDefault(k,List.of());
            if(a.size()==b.size()) continue;
            List<String> evidence=new ArrayList<>();
            a.stream().limit(20).forEach(line->evidence.add("base "+line));
            b.stream().limit(20).forEach(line->evidence.add("head "+line));
            var row = row(k.service,k.operation,a.size(),b.size(),evidence,"호출 위치");
            Double custom = profile.usdPerMillionRequests.get(k.service+"/"+k.operation);
            if (custom != null && row.usdPerMillion() == null) {
                evidence.add("기준 커밋의 .prguard/aws-cost-profile.json · 호출 100만 회당 USD " + custom);
                row = new Row(k.service,k.operation,a.size(),b.size(),evidence,custom,null,"호출 위치");
            }
            rows.add(row);
        }
        return new Report(rows,notes,profile.monthlyRuns);
    }
}
