package com.yuwatang.reservation;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.yuwatang.reservation.Data.*;

/** Daily source discoveries only add identity records. Never replay money or infer first-charge ownership. */
@Service
class Ku52MemberDiscovery {
    final Data d; final TransactionTemplate tx; final Ku52MemberSync sync;
    Ku52MemberDiscovery(Data d, PlatformTransactionManager tm, Ku52MemberSync sync){this.d=d;this.tx=new TransactionTemplate(tm);this.sync=sync;}
    static Instant instant(String value){
        try{return OffsetDateTime.parse(value).toInstant();}catch(RuntimeException e){throw error(400,"新增会员时间须包含明确时区。");}
    }
    static String normalizedTime(String value){return value.isBlank()?"":instant(value).atZone(ZONE).toOffsetDateTime().toString();}
    static boolean within(String value,Instant start,Instant end){return !value.isBlank()&&!instant(value).isBefore(start)&&instant(value).isBefore(end);}
    @SuppressWarnings("unchecked")
    Map<String,Object> accept(Map<String,Object> in){
        if(!sync.enabled()||!sync.source.ku52())throw error(409,"酷鼠同步尚未启用，未导入新增会员。");
        Instant start=instant(text(in,"from",1,40)),end=instant(text(in,"until",1,40));
        if(!start.isBefore(end)||start.isBefore(Instant.parse("2000-01-01T00:00:00Z"))||end.isAfter(Instant.now().plusSeconds(300)))
            throw error(400,"补查时间范围不正确。");
        if(!(in.get("members") instanceof List<?> members)||members.isEmpty()||members.size()>100)throw error(400,"每批须包含1至100条新增会员。");
        return tx.execute(status->{
            MemberMatching.lock(d);
            Map<String,Integer> counts=new LinkedHashMap<>();Set<String> phones=new LinkedHashSet<>();
            for(Object item:members){
                if(!(item instanceof Map<?,?>))throw error(400,"新增会员格式不正确。");
                String state=acceptRow(d.object(item),start,end,phones);counts.merge(state,1,Integer::sum);
            }
            MemberMatching.refreshAfterImport(d,phones);
            return Map.of("processed",members.size(),"counts",counts,"financialWrites",false);
        });
    }
    String acceptRow(Map<String,Object> row,Instant start,Instant end,Set<String> phones){
        String shop=text(row,"sourceShop",1,32),member=text(row,"sourceMember",1,32),store=text(row,"storeId",1,64);
        if(!shop.matches("[0-9]{1,32}")||!member.matches("[0-9]{1,32}"))throw error(400,"酷鼠档案编号不正确。");
        String key="ku52:"+shop+":"+member;
        d.one("SELECT id FROM store WHERE id=?",store);
        String created=normalizedTime(text(row,"sourceCreatedAt",0,40)),first=normalizedTime(text(row,"firstCardAt",0,40));
        boolean unknown=created.isBlank()&&first.isBlank();
        if(!unknown&&!within(created,start,end)&&!within(first,start,end))return "OUT_OF_WINDOW";
        String name=text(row,"name",0,60),rawPhone=text(row,"phone",0,100),grade=text(row,"memberGrade",0,60);
        String source=d.stringify(row);if(source.length()>65535)throw error(400,"单条源档案过大，未导入。");
        String reason=unknown||bool(row,"timeUnverified")?"SOURCE_TIME_UNVERIFIED":"";
        if(!"20".equals(str(row,"haveCardCode")))reason="MEMBERSHIP_UNCONFIRMED";
        if(name.isBlank())reason="NAME_REQUIRED";
        var parsed=MemberPhone.parse(rawPhone);
        if(!rawPhone.isBlank()&&(!parsed.valid()||parsed.review()))reason="PHONE_REVIEW_REQUIRED";
        String phone=parsed.valid()&&!parsed.review()?parsed.normalized():"";
        new BookingLocks(d).acquire(List.of("customer-external:"+key,"phone:"+phone));
        var existing=d.rows("SELECT customer_profile_id id FROM customer_import_key WHERE external_id=? UNION SELECT id FROM customer_profile WHERE external_id=?",key,key);
        String pid="",state="REVIEW";
        if(existing.size()>1)reason="SOURCE_KEY_CONFLICT";
        else if(existing.size()==1){
            pid=str(existing.get(0),"id");
            var profile=d.one("SELECT phone,original_store_id FROM customer_profile WHERE id=?",pid);
            if(!str(profile,"phone").equals(phone))reason="SOURCE_PHONE_CHANGED";
            if(reason.isBlank()){
                state="KNOWN";
                if(str(profile,"originalStoreId").isBlank())reason="FIRST_RECHARGE_UNVERIFIED";
            }
        }else if(reason.isBlank()){
            var hits=phone.isBlank()?List.<Map<String,Object>>of():d.rows("SELECT * FROM customer_profile WHERE phone=?",phone);
            if(!hits.isEmpty()){
                // A unique same-phone hit is not permission to merge two imported member identities.
                var hit=hits.get(0);String target=str(hit,"id");
                if(hits.size()!=1||!str(hit,"externalId").isBlank()||bool(hit,"memberVerified")||
                    !str(hit,"name").equals(name)||d.count("SELECT COUNT(*) FROM customer_import_key WHERE customer_profile_id=?",target)>0)
                    reason="PHONE_IDENTITY_CONFLICT";
                else{pid=target;state="LINKED";}
            }else{
                pid=id();state="CREATED";
                // Source shop is a visibility association, NEVER assumed to be the first recharge shop.
                d.update("INSERT INTO customer_profile("+CustomerRecords.COLUMNS+") VALUES(?,?,?,?,?,?,?,?,?)",pid,phone.isBlank()?null:phone,name,true,grade,null,"",key,now());
                var evidence=new LinkedHashMap<String,Object>();evidence.put("externalId",key);evidence.put("phone",rawPhone);
                CustomerRecords.preparePhone(evidence);var records=new CustomerRecords(d);
                records.contact(pid,phone,phone.isBlank()?"UNKNOWN":"PROVIDED",phone.isBlank()?"酷鼠新增档案暂无可核实联系电话":"");
                records.savePhoneEvidence(pid,evidence);CustomerProfiles.source(d,pid,"IMPORT");
            }
            if(!pid.isBlank()&&reason.isBlank()){
                d.update("INSERT INTO customer_import_key(external_id,customer_profile_id) VALUES(?,?)",key,pid);
                if(state.equals("LINKED"))d.update("UPDATE customer_profile SET member_verified=TRUE WHERE id=?",pid);
                if(d.count("SELECT COUNT(*) FROM store_customer WHERE store_id=? AND customer_profile_id=?",store,pid)==0)
                    d.update("INSERT INTO store_customer VALUES(?,?,?,?,?)",store,pid,"","IMPORT",null);
                if(!phone.isBlank()){phones.add(phone);sync.touch(pid);}
                reason="FIRST_RECHARGE_UNVERIFIED";
                d.update("INSERT INTO audit_log VALUES(?,?,?,?,?,?,?,?)",id(),"system","酷鼠新增会员同步",store,
                    "customer.ku52-discover",pid,"新增来源档案="+key+"；不写入资金；首笔充值归属待核对",now());
            }
        }
        String at=now();
        if(d.update("UPDATE ku52_member_discovery SET customer_profile_id=?,source_created_at=?,first_card_at=?,state=?,review_reason=?,source_json=?,last_seen=? WHERE source_key=?",pid.isBlank()?null:pid,created,first,state,reason,source,at,key)==0)
            d.update("INSERT INTO ku52_member_discovery VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",key,shop,member,store,pid.isBlank()?null:pid,created,first,state,reason,source,at,at);
        return state;
    }
    Map<String,Object> overview(){
        return Map.of("total",d.count("SELECT COUNT(*) FROM ku52_member_discovery"),
            "byState",d.rows("SELECT state,COUNT(*) total FROM ku52_member_discovery GROUP BY state"),
            "needsReview",d.count("SELECT COUNT(*) FROM ku52_member_discovery WHERE review_reason<>''"));
    }
    Map<String,Object> reviews(Map<String,Object> in){
        int page=Math.max(1,Math.min(100000,integer(in,"page",1))),size=Math.max(1,Math.min(100,integer(in,"pageSize",50)));
        return Map.of("items",d.rows("SELECT source_key,source_shop,source_member,store_id,customer_profile_id,state,review_reason,source_created_at,first_card_at,source_json,first_seen,last_seen FROM ku52_member_discovery WHERE review_reason<>'' ORDER BY first_seen,source_key LIMIT ? OFFSET ?",size,(page-1)*size),
            "total",d.count("SELECT COUNT(*) FROM ku52_member_discovery WHERE review_reason<>''"),"page",page,"pageSize",size);
    }
}
