package com.yuwatang.reservation;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MemberPhoneTest {
    @Test void cosmeticFormattingIsNormalizedWithoutInventingDigits(){
        for(String raw:new String[]{"13900005001","+86 139-0000-5001","008613900005001","8613900005001","１３９００００５００１","'139 0000 5001","(+86) 139 0000 5001"}){
            var result=MemberPhone.parse(raw);assertEquals("13900005001",result.normalized(),raw);assertFalse(result.review(),raw);
        }
        assertEquals("+819012345678",MemberPhone.parse("0081 90-1234-5678").normalized());
    }
    @Test void exclamationMarkIsRetainedAsReviewEvidence(){
        for(String raw:new String[]{"13900005001!","１３９００００５００１！","13900005001!!"}){
            var result=MemberPhone.parse(raw);assertEquals(raw,result.original());assertEquals("13900005001",result.normalized());assertTrue(result.review());
        }
    }
    @Test void maskedPartialMultipleAndEmbeddedMarkedNumbersCannotBeGuessed(){
        for(String raw:new String[]{"139****5001","13900005001/13900005002","1390000!5001","客户13900005001","13900005","139O0005001"})assertFalse(MemberPhone.parse(raw).valid(),raw);
        assertEquals("",MemberPhone.authorized(Map.of("authorizedPhone","13900005001","phoneVerifiedAt","")));
        assertEquals("",MemberPhone.authorized(Map.of("phone","13900005001!","phoneVerifiedAt","2026-11-28")));
        assertEquals("13900005001",MemberPhone.authorized(Map.of("phone","139 0000 5001","phoneVerifiedAt","2026-11-28")));
    }
}
