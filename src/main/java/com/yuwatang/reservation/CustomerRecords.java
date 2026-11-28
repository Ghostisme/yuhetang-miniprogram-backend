package com.yuwatang.reservation;

import java.util.*;
import static com.yuwatang.reservation.Data.*;

/** Staff-maintained customer identity and optional, unverified contact details. */
final class CustomerRecords {
    static final Set<String> PHONE_STATES=Set.of("PROVIDED","NO_PHONE","UNKNOWN");
    static final String COLUMNS="id,phone,name,member_verified,member_grade,original_store_id,shared_note,external_id,created_at";
    final Data d;
    CustomerRecords(Data d){this.d=d;}
    static boolean validPhone(String value){return value.matches("1[3-9][0-9]{9}|\\+[1-9][0-9]{6,14}");}
    static String state(String phone,String supplied){
        String status=supplied.isBlank()?(phone.isBlank()?"UNKNOWN":"PROVIDED"):supplied;
        if(!PHONE_STATES.contains(status))throw error(400,"请选择有联系电话、确认无手机号或尚未核实。");
        if(status.equals("PROVIDED")){
            if(!validPhone(phone))throw error(400,"联系电话请填写大陆11位手机号，或带+国家码的国际号码。");
        }else if(!phone.isBlank())throw error(400,"确认无手机号或尚未核实时，请将联系电话留空。");
        return status;
    }
    static String mask(String phone){
        if(phone.isBlank())return "";
        if(phone.matches("1[3-9][0-9]{9}"))return BookingService.mask(phone);
        return phone.length()>7?phone.substring(0,3)+"****"+phone.substring(phone.length()-4):"****";
    }
    void contact(String pid,String phone,String status,String note){
        var formatted=MemberPhone.parse(phone);
        if(!phone.isBlank()&&(!formatted.valid()||formatted.review()))throw error(400,"联系电话含异常标记，请先核实完整号码；不要直接删除感叹号后关联。");
        phone=formatted.normalized();
        state(phone,status);
        String previous=str(d.one("SELECT phone FROM customer_profile WHERE id=?",pid),"phone");
        if(!previous.equals(phone)){
            if(!phone.isBlank()&&d.count("SELECT COUNT(*) FROM customer_profile WHERE phone=? AND id<>?",phone,pid)>0)
                throw error(409,"该联系电话已关联其他客户，请核对身份后处理，不能直接合并。");
            d.update("UPDATE customer_profile SET phone=? WHERE id=?",phone.isBlank()?null:phone,pid);
            // Staff corrections are not phone authorization. Existing financial ownership stays on pid.
            d.update("UPDATE customer_account SET phone_verified_at=NULL WHERE customer_profile_id=?",pid);
            d.update("DELETE FROM member_service_code WHERE customer_profile_id=?",pid);
            d.update("DELETE FROM member_service_binding WHERE customer_profile_id=?",pid);
            d.update("DELETE FROM customer_verified_phone WHERE customer_profile_id=?",pid);
            d.update("UPDATE customer_match_phone SET normalized_phone='',needs_review=FALSE,updated_at=? WHERE customer_profile_id=?",now(),pid);
        }
        if(d.update("UPDATE customer_contact SET phone_status=?,contact_note=?,updated_at=? WHERE customer_profile_id=?",status,note,now(),pid)==0)
            d.update("INSERT INTO customer_contact VALUES(?,?,?,?)",pid,status,note,now());
    }
    List<String> targets(String external,String phone){
        var result=new LinkedHashSet<String>();
        if(!external.isBlank()){
            for(var row:d.rows("SELECT customer_profile_id id FROM customer_import_key WHERE external_id=? UNION SELECT id FROM customer_profile WHERE external_id=?",external,external))result.add(str(row,"id"));
            if(result.size()>1)throw error(409,"原档案编号关联多位客户，需先核对，未自动合并。");
        }
        if(!phone.isBlank())for(var row:d.rows("SELECT id,external_id FROM customer_profile WHERE phone=?",phone)){
            String pid=str(row,"id"),oldExternal=str(row,"externalId");
            if(!result.isEmpty()&&!result.contains(pid))throw error(409,"联系电话和原档案编号对应不同客户，需先核对。");
            if(result.isEmpty()&&!external.isBlank()&&!oldExternal.isBlank()&&!external.equals(oldExternal))
                throw error(409,"同一联系电话对应不同原档案编号，请先确认是否同一人。");
            result.add(pid);
        }
        return List.copyOf(result);
    }
    void validateImport(Map<String,Object> row,Set<String> unique){
        preparePhone(row);
        String phone=text(row,"phone",0,20),external=text(row,"externalId",0,80);
        state(phone,text(row,"phoneStatus",0,16));text(row,"contactNote",0,300);
        if(phone.isBlank()&&external.isBlank())throw error(400,"无手机号会员必须填写唯一原档案编号 externalId。");
        if(!phone.isBlank()&&!unique.add("phone:"+phone))throw error(400,"文件内联系电话重复");
        if(!external.isBlank()&&!unique.add("external:"+external))throw error(400,"文件内原档案编号重复");
        var target=targets(external,phone);
        if(!target.isEmpty()){
            String pid=target.get(0),oldPhone=str(d.one("SELECT phone FROM customer_profile WHERE id=?",pid),"phone");
            if(!oldPhone.equals(phone))throw error(409,"原档案联系电话已变化，请先在客户档案核实修改后再导入。");
            if(!unique.add("profile:"+pid))throw error(400,"文件内多行对应同一客户档案");
        }
    }
    List<String> importResources(Map<String,Object> row){
        var resources=new ArrayList<String>();String phone=str(row,"phone"),external=str(row,"externalId");
        if(!phone.isBlank())resources.add("phone:"+phone);
        if(!external.isBlank())resources.add("customer-external:"+external);
        for(String pid:targets(external,phone))resources.add("customer-profile:"+pid);
        return resources;
    }
    String importRow(Map<String,Object> row,boolean member){
        String phone=str(row,"phone"),external=str(row,"externalId"),store=str(row,"storeId");
        var targets=targets(external,phone);String pid=targets.isEmpty()?id():targets.get(0);
        if(targets.isEmpty())d.update("INSERT INTO customer_profile("+COLUMNS+") VALUES(?,?,?,?,?,?,?,?,?)",pid,phone.isBlank()?null:phone,row.get("name"),member,str(row,"memberGrade"),store,"",external.isBlank()?null:external,now());
        else {
            if(!str(d.one("SELECT phone FROM customer_profile WHERE id=?",pid),"phone").equals(phone))
                throw error(409,"原档案联系电话已变化，请先核实，未覆盖任何资料。");
            d.update("UPDATE customer_profile SET name=?,member_verified=?,member_grade=? WHERE id=?",row.get("name"),member,str(row,"memberGrade"),pid);
            if(!external.isBlank())d.update("UPDATE customer_profile SET external_id=? WHERE id=? AND (external_id IS NULL OR external_id='')",external,pid);
        }
        if(!external.isBlank()&&d.count("SELECT COUNT(*) FROM customer_import_key WHERE external_id=?",external)==0)
            d.update("INSERT INTO customer_import_key(external_id,customer_profile_id) VALUES(?,?)",external,pid);
        if(targets.isEmpty()||row.containsKey("phoneStatus")||row.containsKey("contactNote"))
            contact(pid,phone,state(phone,str(row,"phoneStatus")),text(row,"contactNote",0,300));
        if(d.count("SELECT COUNT(*) FROM store_customer WHERE store_id=? AND customer_profile_id=?",store,pid)==0)
            d.update("INSERT INTO store_customer VALUES(?,?,?,?,?)",store,pid,"","IMPORT",null);
        savePhoneEvidence(pid,row);CustomerProfiles.source(d,pid,"IMPORT");return pid;
    }
    static void preparePhone(Map<String,Object> row){
        if(row.containsKey("_originalPhone"))return;
        String raw=text(row,"phone",0,100);var parsed=MemberPhone.parse(raw);
        if(!raw.isBlank()&&!parsed.valid())throw error(400,"联系电话格式无法可靠识别，请保留原档案编号并先核实号码。");
        if(parsed.review()){
            if(str(row,"externalId").isBlank())throw error(400,"带感叹号的历史号码须填写唯一 externalId，按待核实档案保留，不能自动认领。");
            row.put("phone","");row.put("phoneStatus","UNKNOWN");
        }else row.put("phone",parsed.normalized());
        row.put("_originalPhone",raw);row.put("_normalizedPhone",parsed.normalized());row.put("_phoneNeedsReview",parsed.review());
    }
    void savePhoneEvidence(String pid,Map<String,Object> row){
        String raw=str(row,"_originalPhone");if(raw.isBlank())return;
        if(d.update("UPDATE customer_match_phone SET original_phone=?,normalized_phone=?,needs_review=?,updated_at=? WHERE customer_profile_id=?",raw,str(row,"_normalizedPhone"),bool(row,"_phoneNeedsReview"),now(),pid)==0)
            d.update("INSERT INTO customer_match_phone VALUES(?,?,?,?,?)",pid,raw,str(row,"_normalizedPhone"),bool(row,"_phoneNeedsReview"),now());
    }
    Map<String,Object> create(Admin actor,Map<String,Object> input){
        AdminService.hq(actor);actor.require("customers:master");
        MemberMatching.lock(d);
        CustomerProfiles.checkFields(input,Set.of("name","phone","phoneStatus","contactNote","storeId","originalStoreId","memberVerified","memberGrade","sharedNote","requestKey"));
        String name=CustomerProfiles.customerName(input),phone=text(input,"phone",0,100);
        var formatted=MemberPhone.parse(phone);if(!phone.isBlank()&&(!formatted.valid()||formatted.review()))throw error(400,"请先核实完整联系电话；带感叹号资料请按历史档案导入待核实。");
        phone=formatted.normalized();String status=state(phone,text(input,"phoneStatus",0,16));
        String note=text(input,"contactNote",0,300),store=text(input,"storeId",1,64),grade=text(input,"memberGrade",0,60),shared=text(input,"sharedNote",0,300);
        String home=text(input,"originalStoreId",0,64);if(!home.isBlank())d.one("SELECT id FROM store WHERE id=?",home);
        String key="manual:"+text(input,"requestKey",16,64),hash=CustomerProfiles.digest(d.stringify(new TreeMap<>(input)));
        var resources=new ArrayList<>(List.of("customer-external:"+key,"store:"+store));if(!phone.isBlank())resources.add("phone:"+phone);
        new BookingLocks(d).acquire(resources);d.one("SELECT id FROM store WHERE id=?",store);
        var previous=d.rows("SELECT customer_profile_id,request_hash FROM customer_import_key WHERE external_id=?",key);
        if(!previous.isEmpty()){
            if(!hash.equals(str(previous.get(0),"requestHash")))throw error(409,"提交内容已变化，请重新打开新增档案。");
            return Map.of("id",previous.get(0).get("customerProfileId"),"replayed",true);
        }
        if(!phone.isBlank()&&d.count("SELECT COUNT(*) FROM customer_profile WHERE phone=?",phone)>0)
            throw error(409,"该联系电话已有客户档案，请查找并维护原档案。");
        String pid=id();boolean member=bool(input,"memberVerified");
        d.update("INSERT INTO customer_profile("+COLUMNS+") VALUES(?,?,?,?,?,?,?,?,?)",pid,phone.isBlank()?null:phone,name,member,member?grade:"",member&&!home.isBlank()?home:null,shared,key,now());
        d.update("INSERT INTO customer_import_key VALUES(?,?,?)",key,pid,hash);
        contact(pid,phone,status,note);d.update("INSERT INTO store_customer VALUES(?,?,?,?,?)",store,pid,"","WALKIN",null);
        CustomerProfiles.source(d,pid,"WALKIN");d.audit(actor,store,"customer.create",pid,"新增客户档案；联系电话状态="+status);
        return Map.of("id",pid,"replayed",false);
    }
}
