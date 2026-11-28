package com.yuwatang.reservation;

import java.text.Normalizer;
import java.util.*;

/** Only cosmetic formatting is automatic. A historical ! is evidence to review, not consent. */
final class MemberPhone {
    record Value(String original,String normalized,boolean review,String rule) {
        boolean valid(){return !normalized.isBlank();}
    }
    static Value parse(String input){
        String original=Objects.requireNonNullElse(input,"").trim();
        if(original.isEmpty())return new Value(original,"",false,"EMPTY");
        if(original.length()>100)return new Value(original,"",true,"INVALID");
        String value=Normalizer.normalize(original,Normalizer.Form.NFKC).trim();
        boolean marked=value.endsWith("!");
        if(marked)value=value.replaceFirst("!+$","");
        if(value.startsWith("'"))value=value.substring(1);
        value=value.replaceAll("[\\s\\p{Z}()\\-\u2010-\u2015]","");
        if(value.matches("(?:\\+86|0086|86)1[3-9][0-9]{9}"))value=value.substring(value.length()-11);
        else if(value.matches("00[1-9][0-9]{6,14}"))value="+"+value.substring(2);
        if(!CustomerRecords.validPhone(value))return new Value(original,"",true,"INVALID");
        return new Value(original,value,marked,marked?"MARKED_PHONE":original.equals(value)?"EXACT_PHONE":"NORMALIZED_PHONE");
    }
    static List<String> variants(String canonical){
        var values=new LinkedHashSet<String>();values.add(canonical);
        if(canonical.matches("1[3-9][0-9]{9}"))values.addAll(List.of("+86"+canonical,"0086"+canonical,"86"+canonical));
        return List.copyOf(values);
    }
    static String authorized(Map<String,Object> account){
        if(Data.str(account,"phoneVerifiedAt").isBlank())return "";
        String recorded=Data.str(account,"authorizedPhone");
        // Read older sessions without a destructive data backfill.
        var parsed=parse(recorded.isBlank()?Data.str(account,"phone"):recorded);
        return parsed.valid()&&!parsed.review()?parsed.normalized():"";
    }
}
