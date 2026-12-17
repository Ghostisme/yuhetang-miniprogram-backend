package com.yuwatang.reservation;

import java.util.*;
import static com.yuwatang.reservation.Data.*;

/** Scoped customer directory, including registered users who have not booked yet. */
final class CustomerDirectory {
    final Data d;
    CustomerDirectory(Data d){this.d=d;}
    static final String DIRECTORY="""
        SELECT cp.id,cp.name,cp.phone,cp.member_verified,cp.member_grade,cp.shared_note,cp.created_at,cp.original_store_id,
               sc.store_id,sc.private_note,sc.source,FALSE registration_only,
               ac.registered_name,ac.first_login_at,ac.last_login_at,ac.phone_verified_at,
               cp.external_id,cc.phone_status,cc.contact_note,cp.id customer_number,COALESCE(mp.needs_review,FALSE) match_review
        FROM customer_profile cp LEFT JOIN store_customer sc ON sc.customer_profile_id=cp.id
        LEFT JOIN customer_contact cc ON cc.customer_profile_id=cp.id
        LEFT JOIN customer_match_phone mp ON mp.customer_profile_id=cp.id
        LEFT JOIN (SELECT customer_profile_id,MAX(display_name) registered_name,MIN(first_login_at) first_login_at,
                   MAX(last_login_at) last_login_at,MAX(phone_verified_at) phone_verified_at
                   FROM customer_account GROUP BY customer_profile_id) ac ON ac.customer_profile_id=cp.id
        UNION ALL
        SELECT a.identity_id,a.display_name,a.authorized_phone,FALSE,'','',a.first_login_at,NULL,NULL,'','MINIPROGRAM',TRUE,
               a.display_name,a.first_login_at,a.last_login_at,a.phone_verified_at,NULL,'UNKNOWN','',NULL,
               CASE WHEN a.phone_verified_at IS NOT NULL AND a.phone_verified_at<>'' THEN TRUE ELSE FALSE END
        FROM customer_account a WHERE a.customer_profile_id IS NULL
        """;
    Map<String,Object> list(String store,Map<String,String> filters){return list(store,filters,false);}
    Map<String,Object> list(String store,Map<String,String> filters,boolean showSourceStatus){
        StringBuilder where=new StringBuilder(" WHERE 1=1");List<Object> args=new ArrayList<>();
        if(!store.isBlank()){where.append(" AND c.store_id=?");args.add(store);}
        String search=filters.getOrDefault("search","").trim();
        if(search.length()>80)throw error(400,"搜索内容过长。");
        if(!search.isBlank()){
            var phone=MemberPhone.parse(search);
            where.append(" AND (c.name LIKE ? OR c.registered_name LIKE ? OR c.phone LIKE ? OR c.id=? OR c.external_id=? OR EXISTS(SELECT 1 FROM member_wallet mw WHERE mw.customer_profile_id=c.id AND mw.external_account=?"+(store.isBlank()?"":" AND mw.store_id=?")+") OR EXISTS(SELECT 1 FROM ku52_member_card kc WHERE kc.customer_profile_id=c.id AND (kc.card_number=? OR kc.member_number=?)"+(store.isBlank()?"":" AND kc.store_id=?")+") OR EXISTS(SELECT 1 FROM customer_match_phone mp WHERE mp.customer_profile_id=c.id AND mp.normalized_phone=?) OR EXISTS(SELECT 1 FROM customer_import_key ik WHERE ik.customer_profile_id=c.id AND ik.external_id=?)");
            for(int i=0;i<3;i++)args.add("%"+search.replace("%","").replace("_","").replace("\\","")+"%");
            args.add(search);args.add(search);args.add(search);if(!store.isBlank())args.add(store);
            args.add(search);args.add(search);if(!store.isBlank())args.add(store);
            args.add(phone.valid()?phone.normalized():search);args.add(search);
            if(phone.valid()){
                var variants=MemberPhone.variants(phone.normalized());
                where.append(" OR c.phone IN ("+String.join(",",Collections.nCopies(variants.size(),"?"))+")");
                args.addAll(variants);
            }
            where.append(")");
        }
        String member=filters.getOrDefault("member","");
        String contact=filters.getOrDefault("phoneStatus","");
        if(!contact.isBlank()){
            if(!CustomerRecords.PHONE_STATES.contains(contact))throw error(400,"联系电话筛选条件不正确。");
            where.append(" AND (CASE WHEN c.phone IS NOT NULL AND c.phone<>'' THEN 'PROVIDED' ELSE COALESCE(c.phone_status,'UNKNOWN') END)=?");args.add(contact);
        }
        if(!member.isBlank()){
            if(!Set.of("MEMBER","NON_MEMBER").contains(member))throw error(400,"会员筛选条件不正确。");
            where.append(" AND c.member_verified=?");args.add(member.equals("MEMBER"));
        }
        String source=filters.getOrDefault("source","");
        if(!source.isBlank()){
            if(!CustomerProfiles.SOURCES.contains(source))throw error(400,"客户来源筛选条件不正确。");
            where.append(" AND ((c.registration_only=TRUE AND ?='MINIPROGRAM') OR EXISTS (SELECT 1 FROM customer_source cs WHERE cs.customer_profile_id=c.id AND cs.source=?) OR c.source=?)");
            args.add(source);args.add(source);args.add(source);
        }
        int page=page(filters.getOrDefault("page","1")),total=d.count("SELECT COUNT(*) FROM ("+DIRECTORY+") c"+where,args.toArray());
        args.add(30);args.add((page-1)*30);
        var rows=d.rows("SELECT c.* FROM ("+DIRECTORY+") c"+where+" ORDER BY c.created_at DESC,c.id,c.store_id LIMIT ? OFFSET ?",args.toArray());
        var ids=rows.stream().filter(r->!bool(r,"registrationOnly")).map(r->str(r,"id")).distinct().toList();
        Map<String,LinkedHashSet<String>> sources=new HashMap<>();
        if(!ids.isEmpty())for(var row:d.rows("SELECT customer_profile_id,source FROM customer_source WHERE customer_profile_id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+") ORDER BY first_seen_at,source",ids.toArray()))
            sources.computeIfAbsent(str(row,"customerProfileId"),key->new LinkedHashSet<>()).add(str(row,"source"));
        var unmappedSource=new HashSet<String>();
        if(showSourceStatus&&!ids.isEmpty())for(var row:d.rows("SELECT customer_profile_id FROM ku52_sync_job WHERE last_error='SOURCE_STORE_UNMAPPED' AND customer_profile_id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")",ids.toArray()))
            unmappedSource.add(str(row,"customerProfileId"));
        Map<String,String> storeNames=new HashMap<>();for(var storeRow:d.rows("SELECT id,name FROM store"))storeNames.put(str(storeRow,"id"),str(storeRow,"name"));
        for(var row:rows){
            var channels=new LinkedHashSet<>(sources.getOrDefault(str(row,"id"),new LinkedHashSet<>()));
            if(CustomerProfiles.SOURCES.contains(str(row,"source")))channels.add(str(row,"source"));
            if(!str(row,"firstLoginAt").isBlank())channels.add("MINIPROGRAM");
            String rawPhone=str(row,"phone");
            row.put("matchReview",bool(row,"matchReview")||MemberPhone.parse(rawPhone).review());
            row.put("phoneStatus",rawPhone.isBlank()?(str(row,"phoneStatus").isBlank()?"UNKNOWN":str(row,"phoneStatus")):"PROVIDED");
            row.put("contactNote",str(row,"contactNote"));
            row.put("sources",List.copyOf(channels));row.put("phone",CustomerRecords.mask(rawPhone));
            row.put("phoneVerified",!str(row,"phoneVerifiedAt").isBlank());
            row.put("memberLinkStatus",bool(row,"registrationOnly")?(!str(row,"phoneVerifiedAt").isBlank()?"REVIEW_REQUIRED":"PHONE_REQUIRED"):"PROFILE");
            row.put("memberStatus",bool(row,"memberVerified")?"MEMBER":"NON_MEMBER");
            if(!bool(row,"memberVerified")&&unmappedSource.contains(str(row,"id")))row.put("memberSourcePending",true);
            row.put("memberStoreName",bool(row,"memberVerified")?storeNames.getOrDefault(str(row,"originalStoreId"),""):"");
        }
        return Map.of("items",rows,"total",total,"page",page,"pageSize",30);
    }
    static int page(String input){try{int page=Integer.parseInt(input);if(page<1||page>100000)throw new NumberFormatException();return page;}catch(NumberFormatException e){throw error(400,"分页参数不正确。");}}
    void save(Admin a,String id,Map<String,Object> in){
        MemberMatching.lock(d);
        String store=text(in,"storeId",0,64);a.store(store);var previous=d.one("SELECT * FROM customer_profile WHERE id=?",id);
        String lockedPhone=str(previous,"phone");
        new BookingLocks(d).acquire("customer-profile:"+id,"phone:"+lockedPhone,"phone:"+str(in,"phone"));
        previous=d.one("SELECT * FROM customer_profile WHERE id=?",id);
        if(!lockedPhone.equals(str(previous,"phone")))throw error(409,"联系电话已由其他操作修改，请刷新档案后再保存。");
        boolean contactEdit=in.containsKey("phone")||in.containsKey("phoneStatus")||in.containsKey("contactNote");
        if(contactEdit&&(!a.hq()||!a.permissions().contains("customers:master")))throw error(403,"联系电话须由总部核实维护。");
        if(!store.isBlank()){
            d.one("SELECT * FROM store_customer WHERE customer_profile_id=? AND store_id=?",id,store);
            d.update("UPDATE store_customer SET private_note=? WHERE customer_profile_id=? AND store_id=?",text(in,"privateNote",0,1000),id,store);
        }else if(!a.hq()||!a.permissions().contains("customers:master"))throw error(403,"只有总部可维护未关联门店的客户档案。");
        if(a.hq()&&a.permissions().contains("customers:master")){
            if(contactEdit){
                String phone=in.containsKey("phone")?text(in,"phone",0,100):str(previous,"phone");
                var parsed=MemberPhone.parse(phone);
                if(!phone.isBlank()&&(!parsed.valid()||parsed.review()))throw error(400,"请核实完整联系电话，带感叹号资料不能直接作为已核实号码。");
                phone=parsed.normalized();
                var contact=d.rows("SELECT phone_status,contact_note FROM customer_contact WHERE customer_profile_id=?",id);
                String oldStatus=contact.isEmpty()?"":str(contact.get(0),"phoneStatus"),oldNote=contact.isEmpty()?"":str(contact.get(0),"contactNote");
                String status=CustomerRecords.state(phone,in.containsKey("phoneStatus")?text(in,"phoneStatus",0,16):oldStatus);
                new CustomerRecords(d).contact(id,phone,status,in.containsKey("contactNote")?text(in,"contactNote",0,300):oldNote);
            }
            String name=in.containsKey("name")?CustomerProfiles.customerName(in):str(d.one("SELECT name FROM customer_profile WHERE id=?",id),"name");
            String home=in.containsKey("originalStoreId")?text(in,"originalStoreId",0,64):str(previous,"originalStoreId");
            if(!home.isBlank())d.one("SELECT id FROM store WHERE id=?",home);
            boolean member=in.containsKey("memberVerified")?bool(in,"memberVerified"):bool(previous,"memberVerified");
            String grade=member?(in.containsKey("memberGrade")?text(in,"memberGrade",0,60):str(previous,"memberGrade")):"";
            String shared=in.containsKey("sharedNote")?text(in,"sharedNote",0,300):str(previous,"sharedNote");
            d.update("UPDATE customer_profile SET name=?,member_verified=?,member_grade=?,shared_note=?,original_store_id=? WHERE id=?",name,member,grade,shared,home.isBlank()?null:home,id);
        }
        d.audit(a,store.isBlank()?null:store,"customer.update",id,"更新客户称呼、会员标签与门店私有跟进；联系资料核实="+contactEdit+"；来源由系统记录");
    }
    Map<String,Object> phone(Admin a,String id){
        var profile=d.one("SELECT phone FROM customer_profile WHERE id=?",id);
        if(!a.hq())d.one("SELECT store_id FROM store_customer WHERE customer_profile_id=? AND store_id=?",id,a.storeId());
        d.audit(a,a.hq()?null:a.storeId(),"customer.phone",id,"查看客户完整授权/联系手机号");return Map.of("phone",str(profile,"phone"));
    }
}
