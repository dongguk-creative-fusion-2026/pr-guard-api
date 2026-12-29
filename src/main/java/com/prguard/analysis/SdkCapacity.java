package com.prguard.analysis;

import java.util.*;
import com.prguard.analysis.AwsSourceCost.Token;

/** A single successful provisioning invocation, held for the reporting period. */
final class SdkCapacity {
    record Shape(String label,long count) {}
    static boolean isCapacity(String label) {
        return label.startsWith("RunInstances · ") || label.startsWith("CreateDBInstance · ")
                || label.startsWith("CreateNatGateway · ");
    }
    private static String word(List<Token> args,int index) {
        return index < 0 || index >= args.size() ? "" : args.get(index).value();
    }
    private static String unquote(String token) {
        if (token.length() < 2) return token;
        char first = token.charAt(0);
        return (first == '\'' || first == '"') && token.charAt(token.length()-1) == first
                ? token.substring(1,token.length()-1) : token;
    }
    private static String field(List<Token> args,String name,String fallback) {
        for (int i=0;i<args.size();i++) {
            String key=unquote(word(args,i));
            if (!key.equalsIgnoreCase(name) || !Set.of("=",":","(").contains(word(args,i+1))) continue;
            String raw=word(args,i+2);
            if (name.equals("InstanceType") && raw.equals("InstanceType") && word(args,i+3).equals(".")
                    && word(args,i+4).matches("[A-Z0-9]+_[A-Z0-9]+") && word(args,i+5).equals(")"))
                return word(args,i+4).toLowerCase(Locale.ROOT).replace('_','.');
            if (!Set.of(",",")","}").contains(word(args,i+3))) return "?";
            if (raw.matches("[0-9]{1,7}") || raw.equalsIgnoreCase("true") || raw.equalsIgnoreCase("false"))
                return raw.toLowerCase(Locale.ROOT);
            return raw.matches("[\"'][a-zA-Z0-9.-]+[\"']") ? raw.substring(1,raw.length()-1) : "?";
        }
        return fallback;
    }
    static Shape describe(String service,String op,List<Token> tokens,int open,String path) {
        if (!(service.equals("ec2") && Set.of("RunInstances","CreateNatGateway").contains(op))
                && !(service.equals("rds") && op.equals("CreateDBInstance"))) return null;
        int depth=1,end=open+1;
        while(end<tokens.size() && depth>0) {
            String token=word(tokens,end++);
            if (token.equals("(")) depth++;
            if (token.equals(")")) depth--;
        }
        var args=tokens.subList(open+1,end);
        var words=new HashSet<String>();
        for(var token:args) words.add(unquote(token.value()).toLowerCase(Locale.ROOT));
        String unresolved=op+" · 설정 확인 필요";
        boolean inline = path.endsWith(".py") ? word(args,1).equals("=")
                : path.endsWith(".java") ? words.contains("builder") || words.contains("->") || words.contains(">")
                : words.contains("{") && word(args,0).equals("new") && word(args,3).equals("{");
        boolean spread=false;
        for(int i=2;i<args.size();i++) if(word(args,i).equals(".") && word(args,i-1).equals(".") && word(args,i-2).equals(".")) spread=true;
        if (!inline || words.contains("*") || spread || words.contains("dryrun") && !field(args,"DryRun","?").equals("false"))
            return new Shape(unresolved,1);
        String label;
        long count=1;
        if (op.equals("RunInstances")) {
            String type=field(args,"InstanceType","?"),min=field(args,"MinCount","?"),max=field(args,"MaxCount","?");
            if (!type.matches("[a-z0-9-]+\\.[a-z0-9]+") || !min.equals(max) || !min.matches("[1-9][0-9]{0,6}")
                    || !Collections.disjoint(words,Set.of("launchtemplate","instancemarketoptions","placement","capacityreservationspecification")))
                return new Shape(unresolved,1);
            label=type+" · Linux/UNIX 공용 온디맨드 기준"; count=Long.parseLong(min);
        } else if (op.equals("CreateDBInstance")) {
            String type=field(args,"DBInstanceClass","?"),engine=field(args,"Engine","?"),multi=field(args,"MultiAZ","false");
            if (!type.matches("db\\.[a-z0-9-]+\\.[a-z0-9]+") || !Set.of("postgres","mysql","mariadb").contains(engine)
                    || !Set.of("true","false").contains(multi) || words.contains("dbclusteridentifier") || words.contains("availabilityzonegroup"))
                return new Shape(unresolved,1);
            label=type+" · "+engine+" · "+(multi.equals("true")?"Multi-AZ":"Single-AZ");
        } else {
            if (!words.contains("subnetid") || !field(args,"AvailabilityMode","zonal").equals("zonal")) return new Shape(unresolved,1);
            label="Zonal NAT";
        }
        return new Shape(op+" · "+label,count);
    }
}
