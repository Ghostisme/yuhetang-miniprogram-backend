package com.yuwatang.reservation;

import jakarta.servlet.http.HttpServletRequest;
import java.text.Normalizer;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import static com.yuwatang.reservation.Data.*;

/** Matching never merges master records, cards, balances or transaction histories. */
@Service
class MemberMatching {
    static void lock(Data d){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Member matching requires an active transaction");
        d.one("SELECT id FROM customer_matching_guard WHERE id=1 FOR UPDATE");
    }
    final Data d;final TransactionTemplate tx;
    MemberMatching(Data d,PlatformTransactionManager tm){this.d=d;tx=new TransactionTemplate(tm);tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);}
    record Hit(String id,Set<String> rules){boolean trusted(){return rules.stream().anyMatch(Set.of("EXACT_PHONE","NORMALIZED_PHONE","VERIFIED_PHONE")::contains);}}
    List<Hit> phoneHits(String phone){return phoneHits(d,phone);}
    static List<Hit> phoneHits(Data d,String phone){
        var value=MemberPhone.parse(phone);if(!value.valid()||value.review())return List.of();
        var variants=new LinkedHashSet<>(MemberPhone.variants(value.normalized()));
        // Historical exclamation-mark variants are evidence only, not trusted phone credentials.
        for(String number:List.copyOf(variants)){variants.add(number+"!");variants.add(number+"！");}
        Map<String,Set<String>> hits=new LinkedHashMap<>();
        for(var row:d.rows("SELECT id,phone FROM customer_profile WHERE phone IN ("+String.join(",",Collections.nCopies(variants.size(),"?"))+")",variants.toArray())){
            var parsed=MemberPhone.parse(str(row,"phone"));
            hits.computeIfAbsent(str(row,"id"),key->new LinkedHashSet<>()).add(parsed.review()?"MARKED_PHONE":parsed.rule());
        }
        // Older imported formatting has no evidence row yet. Normalize it read-only,
        // including full-width digits; do not rewrite contacts or silently erase !.
        for(var row:d.rows("SELECT p.id,p.phone FROM customer_profile p WHERE p.phone IS NOT NULL AND p.phone<>'' AND p.phone NOT REGEXP '^(1[3-9][0-9]{9}|[+][1-9][0-9]{6,14})$' AND NOT EXISTS(SELECT 1 FROM customer_match_phone m WHERE m.customer_profile_id=p.id)")){
            var parsed=MemberPhone.parse(str(row,"phone"));
            if(parsed.normalized().equals(value.normalized()))hits.computeIfAbsent(str(row,"id"),key->new LinkedHashSet<>()).add(parsed.review()?"MARKED_PHONE":"NORMALIZED_PHONE");
        }
        for(var row:d.rows("SELECT customer_profile_id,needs_review FROM customer_match_phone WHERE normalized_phone=?",value.normalized()))
            hits.computeIfAbsent(str(row,"customerProfileId"),key->new LinkedHashSet<>()).add(bool(row,"needsReview")?"MARKED_PHONE":"NORMALIZED_PHONE");
        for(var row:d.rows("SELECT customer_profile_id FROM customer_verified_phone WHERE phone=?",value.normalized()))
            hits.computeIfAbsent(str(row,"customerProfileId"),key->new LinkedHashSet<>()).add("VERIFIED_PHONE");
        return hits.entrySet().stream().map(entry->new Hit(entry.getKey(),entry.getValue())).toList();
    }
    record Relink(String previous,String target,String phone,String rule) {}

    /** Refresh old sessions too: authorization can predate the import by months. */
    boolean refresh(String identity){
        // The common, already-verified member path does not take the global write guard.
        if(relink(d,identity)==null)return false;
        return Boolean.TRUE.equals(tx.execute(status->{lock(d);return refreshLocked(d,identity);}));
    }

    /** Called only while the matching guard is held (booking/import/authorization). */
    static boolean refreshLocked(Data d,String identity){
        Relink change=relink(d,identity);if(change==null)return false;
        d.update("UPDATE customer_account SET customer_profile_id=?,authorized_phone=?,membership_link_rule=? WHERE identity_id=?",
            change.target().isBlank()?null:change.target(),change.phone(),change.rule(),identity);
        if(!change.previous().equals(change.target())||change.rule().equals("REVIEW_REQUIRED")){
            d.update("DELETE FROM member_service_code WHERE identity_id=?",identity);
            d.update("DELETE FROM member_service_binding WHERE identity_id=?",identity);
        }
        boolean linked=!change.rule().equals("REVIEW_REQUIRED");
        if(linked)CustomerProfiles.source(d,change.target(),"MINIPROGRAM");
        d.update("INSERT INTO audit_log VALUES(?,?,?,?,?,?,?,?)",id(),"system","会员关联校验",null,
            linked?"customer.member-auto-link":"customer.member-auto-review",change.target(),
            "核对既有手机号授权；identity="+identity+"；原档案="+change.previous()+"；规则="+change.rule()+"；不合并或修改会员资金与历史",now());
        return true;
    }

    /** Reconcile once after the WHOLE import succeeds, never from its preview or per row. */
    static void refreshAfterImport(Data d,Set<String> phones){
        if(phones.isEmpty())return;
        var canonical=new LinkedHashSet<String>();
        for(String phone:phones){var p=MemberPhone.parse(phone);if(p.valid())canonical.add(p.normalized());}
        if(canonical.isEmpty())return;
        var identities=new LinkedHashSet<String>();var values=new ArrayList<>(canonical);
        for(int start=0;start<values.size();start+=200){
            var batch=values.subList(start,Math.min(start+200,values.size()));
            for(var row:d.rows("SELECT identity_id FROM customer_account WHERE phone_verified_at IS NOT NULL AND phone_verified_at<>'' AND authorized_phone IN ("+String.join(",",Collections.nCopies(batch.size(),"?"))+")",batch.toArray()))identities.add(str(row,"identityId"));
        }
        // Before V21 the authorized number was implicit in the linked profile.
        for(var row:d.rows("SELECT a.identity_id,p.phone FROM customer_account a JOIN customer_profile p ON p.id=a.customer_profile_id WHERE a.authorized_phone='' AND a.phone_verified_at IS NOT NULL AND a.phone_verified_at<>''"))
            if(canonical.contains(MemberPhone.parse(str(row,"phone")).normalized()))identities.add(str(row,"identityId"));
        for(String identity:identities)refreshLocked(d,identity);
    }

    private static Relink relink(Data d,String identity){
        var rows=d.rows("SELECT a.*,p.phone FROM customer_account a LEFT JOIN customer_profile p ON p.id=a.customer_profile_id WHERE a.identity_id=?",identity);
        if(rows.isEmpty())return null;var account=rows.get(0);String phone=MemberPhone.authorized(account);
        if(phone.isBlank()||str(account,"profileConsentAt").isBlank()||str(account,"displayName").isBlank())return null;
        String previous=str(account,"customerProfileId");
        if(!previous.isBlank()&&Set.of("NEW_PROFILE","REVIEW_REQUIRED").contains(str(account,"membershipLinkRule"))
            &&bool(d.one("SELECT member_verified FROM customer_profile WHERE id=?",previous),"memberVerified")){
            // The import may have upgraded the original placeholder in-place. Validate
            // against the final batch, without ever moving an existing financial owner.
            var hits=phoneHits(d,phone);
            if(hits.size()==1&&hits.get(0).trusted()&&hits.get(0).id().equals(previous))
                return new Relink(previous,previous,phone,"PHONE_MATCH");
            return str(account,"membershipLinkRule").equals("REVIEW_REQUIRED")?null:new Relink(previous,previous,phone,"REVIEW_REQUIRED");
        }
        // A manual association, imported record or financial owner is never silently reassigned.
        if(!previous.isBlank()&&!placeholder(d,account))return null;
        var hits=phoneHits(d,phone);
        var candidates=hits.stream().filter(hit->!hit.id().equals(previous)).toList();
        if(candidates.size()==1&&candidates.get(0).trusted()){
            var hit=candidates.get(0);return new Relink(previous,hit.id(),phone,hit.rules().contains("VERIFIED_PHONE")?"VERIFIED_PHONE":"PHONE_MATCH");
        }
        if(!previous.isBlank()&&!candidates.isEmpty()&&!str(account,"membershipLinkRule").equals("REVIEW_REQUIRED"))
            return new Relink(previous,previous,phone,"REVIEW_REQUIRED");
        return null;
    }

    private static boolean placeholder(Data d,Map<String,Object> account){
        if(!Set.of("","NEW_PROFILE","REVIEW_REQUIRED").contains(str(account,"membershipLinkRule")))return false;
        String pid=str(account,"customerProfileId");var profile=d.one("SELECT * FROM customer_profile WHERE id=?",pid);
        if(bool(profile,"memberVerified")||!str(profile,"externalId").isBlank()||!str(profile,"originalStoreId").isBlank()
            ||!str(profile,"memberGrade").isBlank()||!str(profile,"sharedNote").isBlank())return false;
        if(d.count("SELECT COUNT(*) FROM customer_source WHERE customer_profile_id=? AND source='MINIPROGRAM'",pid)==0
            ||d.count("SELECT COUNT(*) FROM customer_source WHERE customer_profile_id=? AND source<>'MINIPROGRAM'",pid)>0
            ||d.count("SELECT COUNT(*) FROM store_customer WHERE customer_profile_id=? AND (private_note<>'' OR source<>'MINIPROGRAM' OR preferred_therapist_id IS NOT NULL)",pid)>0
            ||d.count("SELECT COUNT(*) FROM customer_contact WHERE customer_profile_id=? AND contact_note<>''",pid)>0
            ||d.count("SELECT COUNT(*) FROM customer_import_key WHERE customer_profile_id=?",pid)>0
            ||d.count("SELECT COUNT(*) FROM customer_verified_phone WHERE customer_profile_id=?",pid)>0
            ||d.count("SELECT COUNT(*) FROM dianping_customer_link WHERE customer_profile_id=?",pid)>0)return false;
        return !financialOwner(d,pid);
    }

    private static boolean financialOwner(Data d,String pid){
        return d.count("SELECT COUNT(*) FROM customer_profile WHERE id=? AND member_verified=TRUE",pid)>0
            ||d.count("SELECT COUNT(*) FROM member_wallet WHERE customer_profile_id=?",pid)>0
            ||d.count("SELECT COUNT(*) FROM customer_consumption_history WHERE customer_profile_id=?",pid)>0
            ||d.count("SELECT COUNT(*) FROM ku52_member_card WHERE customer_profile_id=?",pid)>0
            ||d.count("SELECT COUNT(*) FROM ku52_consumption_record WHERE customer_profile_id=?",pid)>0;
    }
    static void permit(Admin a){AdminService.hq(a);a.require("customers:read");a.require("customers:master");a.require("customers:write");a.require("appointments:phone");}
    Map<String,Object> evidence(String customer){
        var profile=d.one("SELECT * FROM customer_profile WHERE id=?",customer);
        var source=d.rows("SELECT * FROM customer_match_phone WHERE customer_profile_id=?",customer);
        var parsed=MemberPhone.parse(source.isEmpty()?str(profile,"phone"):str(source.get(0),"originalPhone"));
        var aliases=d.rows("SELECT phone,verified_at,verification_note FROM customer_verified_phone WHERE customer_profile_id=? ORDER BY phone",customer);
        var current=MemberPhone.parse(str(profile,"phone"));
        return new LinkedHashMap<>(Map.of("originalPhone",parsed.original(),"contactPhone",str(profile,"phone"),"normalizedPhone",current.valid()&&!current.review()?current.normalized():source.isEmpty()?parsed.normalized():str(source.get(0),"normalizedPhone"),"needsReview",source.isEmpty()?parsed.review():bool(source.get(0),"needsReview"),"aliases",aliases));
    }
    boolean identifier(String customer,String number){
        if(number.isBlank())return false;
        return d.count("SELECT COUNT(*) FROM customer_profile WHERE id=? AND (id=? OR external_id=?)",customer,number,number)>0
            ||d.count("SELECT COUNT(*) FROM customer_import_key WHERE customer_profile_id=? AND external_id=?",customer,number)>0
            ||d.count("SELECT COUNT(*) FROM ku52_member_card WHERE customer_profile_id=? AND (member_number=? OR card_number=?)",customer,number,number)>0
            ||d.count("SELECT COUNT(*) FROM member_wallet WHERE customer_profile_id=? AND external_account=?",customer,number)>0;
    }
    static String name(String input){return Normalizer.normalize(input,Normalizer.Form.NFKC).trim().replaceAll("[\\s\\p{Z}]+"," ").toLowerCase(Locale.ROOT);}
    String switchBlock(String from,String to){
        if(from.isBlank()||from.equals(to))return "";
        if(financialOwner(d,from))
            return "该微信已关联另一份会员或资金档案，不能直接切换或合并，请先核实原关联。";
        return "";
    }
    Map<String,Object> preview(Admin actor,String customer,Map<String,Object> input){
        permit(actor);
        var target=d.one("SELECT * FROM customer_profile WHERE id=?",customer);var evidence=evidence(customer);
        String search=text(input,"phone",0,100),enteredName=text(input,"name",0,80),number=text(input,"memberNumber",0,100);
        String canonical=search.isBlank()?str(evidence,"normalizedPhone"):MemberPhone.parse(search).normalized();
        if(!search.isBlank()&&(canonical.isBlank()||MemberPhone.parse(search).review()))throw error(400,"查找微信账号须填写完整、无感叹号的已授权手机号。");
        Map<String,List<Hit>> hitsByPhone=new HashMap<>();
        var args=new ArrayList<Object>();String where;
        if(canonical.isBlank()){where="a.customer_profile_id=?";args.add(customer);}
        else {
            var variants=MemberPhone.variants(canonical);String placeholders=String.join(",",Collections.nCopies(variants.size(),"?"));
            var matched=phoneHits(canonical);hitsByPhone.put(canonical,matched);
            var legacyIds=matched.stream().map(Hit::id).toList();
            // Existing sessions may predate authorized_phone and store a formatted master phone.
            where="(a.authorized_phone=? OR (a.authorized_phone='' AND (p.phone IN ("+placeholders+")";
            args.add(canonical);args.addAll(variants);
            if(!legacyIds.isEmpty()){where+=" OR p.id IN ("+String.join(",",Collections.nCopies(legacyIds.size(),"?"))+")";args.addAll(legacyIds);}
            where+=")))";
        }
        var accounts=d.rows("SELECT a.*,p.phone FROM customer_account a LEFT JOIN customer_profile p ON p.id=a.customer_profile_id WHERE "+where+" AND a.phone_verified_at IS NOT NULL AND a.phone_verified_at<>'' ORDER BY a.identity_id LIMIT 31",args.toArray());
        if(accounts.size()>30)throw error(409,"该号码关联账号过多，请先核实，未自动关联。");
        var candidates=new ArrayList<Map<String,Object>>();
        boolean idProof=identifier(customer,number)&&!enteredName.isBlank()&&name(enteredName).equals(name(str(target,"name")));
        for(var account:accounts){
            String authorized=MemberPhone.authorized(account);if(authorized.isBlank()||!canonical.isBlank()&&!canonical.equals(authorized))continue;
            String existing=str(account,"customerProfileId");var hits=hitsByPhone.computeIfAbsent(authorized,this::phoneHits);
            boolean retained=existing.equals(customer),unique=hits.size()==1&&hits.get(0).id().equals(customer)&&hits.get(0).trusted();
            var rules=new LinkedHashSet<String>();if(retained)rules.add("EXISTING_LINK");
            hits.stream().filter(hit->hit.id().equals(customer)).forEach(hit->rules.addAll(hit.rules()));
            if(idProof)rules.add("MEMBER_NUMBER_AND_NAME");
            String blocked=switchBlock(existing,customer);
            if(str(account,"displayName").isBlank()||str(account,"profileConsentAt").isBlank())blocked="请客户先在小程序完善称呼并同意资料用途。";
            boolean automatic=retained||unique,canLink=blocked.isBlank()&&(automatic||idProof);
            if(!canLink&&blocked.isBlank())blocked="号码未唯一匹配，请填写并核对完整会员号／卡号与档案姓名；仅姓名相同不能关联。";
            boolean aliasAllowed=hits.stream().allMatch(hit->hit.id().equals(customer));
            var snapshot=new LinkedHashMap<String,Object>();snapshot.put("target",target);snapshot.put("account",account);snapshot.put("evidence",evidence);snapshot.put("hits",hits);snapshot.put("name",enteredName);snapshot.put("memberNumber",number);
            var row=new LinkedHashMap<String,Object>();row.put("identityId",str(account,"identityId"));row.put("name",str(account,"displayName"));row.put("phone",CustomerRecords.mask(authorized));
            row.put("lastLoginAt",str(account,"lastLoginAt"));row.put("alreadyLinked",retained);row.put("rules",List.copyOf(rules));row.put("conflictingProfiles",hits.size()>1);
            row.put("automatic",automatic);row.put("canLink",canLink);row.put("canRememberPhone",aliasAllowed);row.put("blockReason",blocked);
            row.put("previewToken",CustomerProfiles.digest(d.stringify(snapshot)));candidates.add(row);
        }
        d.audit(actor,null,"customer.member-match-preview",customer,"核对会员关联候选；数量="+candidates.size()+"；不返回其他档案或资金明细");
        return Map.of("customerId",customer,"name",str(target,"name"),"memberVerified",bool(target,"memberVerified"),"evidence",evidence,"candidates",candidates,
            "message",candidates.isEmpty()?"未找到符合条件且已授权手机号的微信登录。请客户先登录、完成手机号授权，再填写其实际授权号码查询。":"候选仅供核实，不代表已经绑定；多规则冲突不会自动合并。");
    }
    @SuppressWarnings("unchecked") Map<String,Object> confirm(Admin actor,String customer,Map<String,Object> input){
        permit(actor);if(!bool(input,"verified"))throw error(400,"请确认已核实客户本人及会员资料。");
        String identity=text(input,"identityId",1,64),token=text(input,"previewToken",64,64),reason=text(input,"reason",8,500);
        return tx.execute(status->{
            // One shared guard precedes all matching-related writes; the preview is re-evaluated inside it.
            lock(d);
            var result=preview(actor,customer,input);
            var candidates=(List<Map<String,Object>>)result.get("candidates");
            var candidate=candidates.stream().filter(row->identity.equals(str(row,"identityId"))).findFirst().orElseThrow(()->error(409,"微信授权或候选已变化，请重新匹配。"));
            if(!token.equals(str(candidate,"previewToken")))throw error(409,"会员资料、授权或匹配结果已变化，请重新匹配后确认。");
            if(!bool(candidate,"canLink"))throw error(409,str(candidate,"blockReason"));
            var account=d.one("SELECT a.*,p.phone FROM customer_account a LEFT JOIN customer_profile p ON p.id=a.customer_profile_id WHERE a.identity_id=?",identity);
            String authorized=MemberPhone.authorized(account);
            if(bool(input,"rememberPhone")){
                if(!bool(candidate,"canRememberPhone"))throw error(409,"该号码还对应其他档案，只能核实本次微信关联，不能保存为自动匹配号码。");
                if(d.update("UPDATE customer_verified_phone SET verified_by=?,verification_note=?,verified_at=? WHERE phone=? AND customer_profile_id=?",actor.id(),reason,now(),authorized,customer)==0)
                    d.update("INSERT INTO customer_verified_phone VALUES(?,?,?,?,?)",authorized,customer,actor.id(),reason,now());
            }
            String previous=str(account,"customerProfileId");
            d.update("UPDATE customer_account SET customer_profile_id=?,authorized_phone=?,membership_link_rule='ADMIN_VERIFIED' WHERE identity_id=?",customer,authorized,identity);
            // Old service-account links must never follow a newly reassigned customer identity.
            if(!previous.equals(customer)){
                d.update("DELETE FROM member_service_code WHERE identity_id=?",identity);
                d.update("DELETE FROM member_service_binding WHERE identity_id=?",identity);
            }
            CustomerProfiles.source(d,customer,"MINIPROGRAM");
            d.audit(actor,null,"customer.member-link",customer,"核实微信关联；identity="+identity+"；原档案="+previous+"；依据="+reason+"；规则="+candidate.get("rules")+"；保留全部档案与资金数据");
            return Map.<String,Object>of("linked",true,"customerId",customer,"rememberedPhone",bool(input,"rememberPhone"));
        });
    }
    void revokeAlias(Admin actor,String customer,String phone){
        permit(actor);tx.executeWithoutResult(status->{lock(d);d.one("SELECT id FROM customer_profile WHERE id=?",customer);
            d.update("DELETE FROM customer_verified_phone WHERE customer_profile_id=? AND phone=?",customer,phone);
            d.audit(actor,null,"customer.member-alias-remove",customer,"移除已核实备用号码；不改变现有资金或会员档案");});
    }
}

@RestController
@RequestMapping("/api/admin/customers/{id}/member-matching")
class MemberMatchingApi {
    final AuthService auth;final MemberMatching matching;
    MemberMatchingApi(AuthService auth,MemberMatching matching){this.auth=auth;this.matching=matching;}
    @PostMapping("/preview") @Permit("customers:master") Map<String,Object> preview(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> input){return matching.preview(auth.admin(r),id,input);}
    @PostMapping("/confirm") @Permit("customers:master") Map<String,Object> confirm(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> input){return matching.confirm(auth.admin(r),id,input);}
    @DeleteMapping("/alias") @Permit("customers:master") Map<String,Object> revoke(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object> input){matching.revokeAlias(auth.admin(r),id,text(input,"phone",1,20));return Map.of("removed",true);}
}
