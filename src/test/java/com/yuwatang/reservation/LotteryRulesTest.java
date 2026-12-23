package com.yuwatang.reservation;

import com.yuwatang.reservation.LotteryRules.*;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LotteryRulesTest {
    static Person person(String id,int weight,String hired,String... tags){return new Person(id,"测试店","1号",Set.of(tags),hired,true,true,weight);}
    static Prize prize(String code,int remaining,Set<String> pool,String... reserved){return new Prize("id-"+code,code,remaining,pool,List.of(reserved));}
    static Settings settings(Rule... rules){return new Settings(true,true,List.of(rules));}
    static Set<String> ids(Prize prize,List<Prize> prizes,List<Person> people,Settings settings,Set<String> winners){return LotteryRules.eligible(prize,prizes,people,settings,winners,Set.of()).keySet();}

    @Test void zeroWeightUnsignedNonDrawableAndExistingWinnersNeverQualify(){
        var p=prize("p1",9,Set.of());
        var people=List.of(person("ok",100,""),person("zero",0,""),person("won",100,""),
            new Person("unsigned","测试店","",Set.of(),"",true,false,100),new Person("guest","来宾","",Set.of(),"",false,true,100));
        assertEquals(Set.of("ok"),ids(p,List.of(p),people,settings(),Set.of("won")));
        var open=new Settings(false,false,List.of());
        assertEquals(Set.of("ok","won","unsigned"),ids(p,List.of(p),people,open,Set.of("won")));
    }
    @Test void hireDateRuleLimitsPrizesIncludingUnknownDatesOnlyWhenConfigured(){
        var small=prize("p5",3,Set.of());var big=prize("p6",3,Set.of());var all=List.of(small,big);
        var people=List.of(person("old",100,"2026-01-06"),person("new",100,"2026-01-07"),person("unknown",100,""));
        var strict=settings(new Rule(true,"HIRED_AFTER","2026-01-06",true,"ONLY_PRIZES",Set.of("p5"),100));
        assertEquals(Set.of("old","new","unknown"),ids(small,all,people,strict,Set.of()));assertEquals(Set.of("old"),ids(big,all,people,strict,Set.of()));
        assertEquals(Set.of("old","unknown"),ids(big,all,people,settings(new Rule(true,"HIRED_AFTER","2026-01-06",false,"ONLY_PRIZES",Set.of("p5"),100)),Set.of()));
        assertEquals(3,ids(big,all,people,settings(new Rule(false,"HIRED_AFTER","2026-01-06",true,"ONLY_PRIZES",Set.of("p5"),100)),Set.of()).size());
    }
    @Test void reservedPeopleAreHeldForTheirPrizeAndReleasedWhenItIsFinished(){
        var small=prize("p1",1,Set.of());var top=prize("p2",1,Set.of(),"vip");var people=List.of(person("vip",100,""),person("a",100,""));
        assertEquals(Set.of("a"),ids(small,List.of(small,top),people,settings(),Set.of()));
        assertEquals(List.of("vip"),LotteryRules.choose(LotteryRules.eligible(top,List.of(small,top),people,settings(),Set.of(),Set.of()),top.reserved(),1,new Random(1)));
        assertEquals(Set.of("vip","a"),ids(small,List.of(small,prize("p2",0,Set.of(),"vip")),people,settings(),Set.of()));
        assertEquals(Set.of("a"),ids(prize("p3",1,Set.of("a")),List.of(),people,settings(),Set.of()));
    }
    @Test void weightsChangeOddsAndDrawsNeverRepeatAPerson(){
        var eligible=new LinkedHashMap<String,Long>();eligible.put("double",200L);eligible.put("normal",100L);
        var random=new SplittableRandom(7);int first=0;for(int i=0;i<30000;i++)if(LotteryRules.choose(eligible,List.of(),1,random).get(0).equals("double"))first++;
        assertEquals(2/3.0,first/30000.0,.02);
        var many=IntStream.range(0,50).boxed().collect(Collectors.toMap(i->"p"+i,i->100L));
        assertEquals(50,new HashSet<>(LotteryRules.choose(many,List.of(),80,random)).size());
        var p=prize("p1",1,Set.of());
        assertEquals(50_000L,LotteryRules.weight(person("t",100,"","新人"),p,settings(new Rule(true,"TAG","新人",false,"WEIGHT",Set.of(),50))));
        assertEquals(0L,LotteryRules.weight(person("t",100,"","新人"),p,settings(new Rule(true,"TAG","新人",false,"EXCLUDE_PRIZES",Set.of("p1"),100))));
    }
    @Test void stackedMaximumRulesNeverOverflow(){
        var p=prize("p1",300,Set.of());
        for(int stacked=1;stacked<=50;stacked++){
            var boost=new Rule[stacked];Arrays.fill(boost,new Rule(true,"TAG","加倍",false,"WEIGHT",Set.of(),1000));
            var people=new ArrayList<Person>();people.add(person("normal",100,""));
            for(int i=0;i<299;i++)people.add(person("boosted"+i,LotteryRules.MAX_WEIGHT,"","加倍"));
            var eligible=LotteryRules.eligible(p,List.of(p),people,settings(boost),Set.of(),Set.of());
            assertEquals(300,eligible.size(),"rules: "+stacked);
            assertTrue(eligible.get("boosted0")>eligible.get("normal"),"rules: "+stacked);
            assertTrue(eligible.values().stream().reduce(0L,Math::addExact)>0);
            assertEquals(300,new HashSet<>(LotteryRules.choose(eligible,List.of(),300,new Random(stacked))).size());
        }
    }
}
