package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.yuwatang.reservation.Data.*;

/** Scheduled worker inbox and read-only source snapshots, independent of customer date filters. */
@Service
class Ku52MemberSync {
    // The colon is not allowed in imported physical store IDs.
    static final String HQ_SCOPE="ku52:hq",HQ_NAME="裕和堂总部";
    private static final Logger log=LoggerFactory.getLogger(Ku52MemberSync.class);
    private static final String[] LOCKS={"ku52-worker-claim","ku52-snapshot"};
    private static final Set<String> DIAGNOSTIC_CODES=Set.of(("SOURCE_AMOUNT_INVALID SOURCE_STORE_UNMAPPED " +
        "SOURCE_IDENTITY_MISMATCH SOURCE_CARDS_INCOMPLETE SOURCE_TOTAL_MISMATCH SOURCE_CARD_INVALID " +
        "SOURCE_CARD_CONFLICT SOURCE_COLLECTION_LIMIT SOURCE_ORDERS_INCOMPLETE SOURCE_ORDER_STATUS_UNKNOWN " +
        "SOURCE_PROJECT_MISSING SOURCE_ORDER_CONFLICT SOURCE_ORDER_INVALID SOURCE_ORDER_TIME_INVALID " +
        "SOURCE_ORDER_AMOUNT_INVALID SOURCE_ORDERS_UNAVAILABLE SOURCE_PHONE_INVALID SOURCE_MEMBER_COUNT_INVALID " +
        "SOURCE_MEMBER_ID_INVALID SOURCE_SESSION_MISSING SOURCE_SESSION_EXPIRED SOURCE_SESSION_INVALID " +
        "SOURCE_ENDPOINT_NOT_ALLOWED SOURCE_CARD_TYPE_NOT_ALLOWED SOURCE_LOGIN_REQUIRED SOURCE_ACCESS_STOPPED " +
        "SOURCE_REDIRECT_BLOCKED SOURCE_HTTP_ERROR SOURCE_RESPONSE_TOO_LARGE SOURCE_RESPONSE_INVALID " +
        "SOURCE_QUERY_REJECTED SOURCE_RESPONSE_ENDPOINT_MISMATCH API_ORIGIN_INVALID API_HTTPS_REQUIRED " +
        "SYNC_TOKEN_INVALID SERVER_LOGIN_PAUSED SOURCE_TIMEOUT SYNC_PUBLISH_FAILED UNEXPECTED_ERROR").split(" "));
    String diagnostic(Map<String,Object> in,String key,String fallback){
        String code=str(in,key);return DIAGNOSTIC_CODES.contains(code)?code:fallback;
    }
    final Data d; final TransactionTemplate tx; final String token; final int interval=86400;
    final MemberDataSource source; final LocalTime dailyTime; final int retrySeconds;
    Ku52MemberSync(Data d, PlatformTransactionManager tm, MemberDataSource source,
        @Value("${app.ku52.sync-token:}") String token,
        @Value("${app.ku52.daily-time:03:00}") String dailyTime,
        @Value("${app.ku52.retry-seconds:300}") int retrySeconds) {
        this.d=d;this.tx=new TransactionTemplate(tm);this.source=source;this.token=token;
        this.dailyTime=LocalTime.parse(dailyTime);this.retrySeconds=Math.max(60,Math.min(3600,retrySeconds));
    }
    boolean enabled(){return token.length()>=32;}
    void authorize(String value){
        if(!enabled()||value==null||!MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),value.getBytes(StandardCharsets.UTF_8)))throw error(403,"同步凭证无效。");
    }
    /** Persist missing jobs independently of all page reads, including newly imported customers. */
    @Scheduled(fixedDelayString="${app.ku52.scan-delay-ms:60000}",initialDelayString="${app.ku52.scan-initial-delay-ms:10000}")
    void scanCustomers(){
        if(!enabled()||!source.ku52())return;
        try{
            int confirmed=reconcileMemberships();
            if(confirmed>0)log.info("KU52 membership reconciliation confirmed {} customer profiles; existing financial data preserved",confirmed);
            enqueueCustomers();
        }catch(RuntimeException e){log.warn("KU52 automatic queue scan failed; next scan will retry ({})",e.getClass().getSimpleName());}
    }
    /** A successfully validated source card is membership evidence, even at zero balance.
     *  A search hit, login success, pending job or consumption alone is not evidence.
     *  Keep this separate from phone authorization and from ownership of financial rows. */
    private static final String MEMBERSHIP_EVIDENCE="p.member_verified=FALSE AND EXISTS(SELECT 1 FROM ku52_member_card c WHERE c.customer_profile_id=p.id) AND EXISTS(SELECT 1 FROM ku52_sync_job j WHERE j.customer_profile_id=p.id AND j.last_success<>'')";
    private boolean promoteMembershipLocked(String customer){
        if(!source.ku52())return false;
        var rows=d.rows("SELECT p.id,p.phone FROM customer_profile p WHERE p.id=? AND "+MEMBERSHIP_EVIDENCE,customer);
        if(rows.isEmpty())return false;
        if(d.update("UPDATE customer_profile SET member_verified=TRUE WHERE id=? AND member_verified=FALSE",customer)!=1)return false;
        d.update("INSERT INTO audit_log VALUES(?,?,?,?,?,?,?,?)",id(),"system","酷鼠会员身份校正",null,
            "customer.member-source-confirm",customer,"依据已成功核验且关联本档案的酷鼠会员卡确认身份；不变更手机号、归属门店、余额或消费记录",now());
        return true;
    }
    /** Repair old successful snapshots in bounded batches, without another KU52 request. */
    int reconcileMemberships(){
        if(!source.ku52())return 0;
        var candidates=d.rows("SELECT p.id FROM customer_profile p WHERE "+MEMBERSHIP_EVIDENCE+" ORDER BY p.id LIMIT 500");
        if(candidates.isEmpty())return 0;
        return tx.execute(status->{
            MemberMatching.lock(d);
            int count=0;var phones=new LinkedHashSet<String>();
            for(var row:candidates){
                String customer=str(row,"id");
                if(promoteMembershipLocked(customer)){count++;phones.add(str(d.one("SELECT phone FROM customer_profile WHERE id=?",customer),"phone"));}
            }
            MemberMatching.refreshAfterImport(d,phones);
            return count;
        });
    }
    /** Existing authorized mini-program sessions get the correction on the next read. */
    boolean reconcileMembership(String customer){
        if(!source.ku52()||customer.isBlank()||d.count("SELECT COUNT(*) FROM customer_profile p WHERE p.id=? AND "+MEMBERSHIP_EVIDENCE,customer)==0)return false;
        return Boolean.TRUE.equals(tx.execute(status->{
            MemberMatching.lock(d);boolean changed=promoteMembershipLocked(customer);
            if(changed)MemberMatching.refreshAfterImport(d,Set.of(str(d.one("SELECT phone FROM customer_profile WHERE id=?",customer),"phone")));
            return changed;
        }));
    }
    void reconcileIdentityMembership(String identity){
        if(!source.ku52())return;
        var rows=d.rows("SELECT customer_profile_id FROM customer_account WHERE identity_id=?",identity);
        if(!rows.isEmpty())reconcileMembership(str(rows.get(0),"customerProfileId"));
    }
    int enqueueCustomers(){
        if(!enabled()||!source.ku52())return 0;
        return tx.execute(status->{
            new BookingLocks(d).acquire(LOCKS);
            // Bounded scans avoid a long transaction during a large import. Each scan resumes
            // with profiles that have no job; existing leases and successful snapshots stay intact.
            var customers=d.rows("SELECT p.id FROM customer_profile p LEFT JOIN ku52_sync_job j ON j.customer_profile_id=p.id WHERE j.customer_profile_id IS NULL AND p.phone IS NOT NULL AND p.phone<>'' ORDER BY p.id LIMIT 500");
            for(var customer:customers)insertJob(str(customer,"id"));
            return customers.size();
        });
    }
    void insertJob(String customer){
        d.update("INSERT INTO ku52_sync_job VALUES(?,?,?,?,?,?,?,?,?,?)",customer,"WAITING",0,0,"","","","",null,false);
    }
    Instant nextDaily(Instant after){
        var local=after.atZone(ZONE);var next=local.toLocalDate().atTime(dailyTime).atZone(ZONE);
        if(!next.toInstant().isAfter(after))next=next.plusDays(1);
        return next.toInstant();
    }
    Map<String,Object> overview(){
        long epoch=System.currentTimeMillis();
        var result=new LinkedHashMap<String,Object>(Map.of("enabled",enabled()&&source.ku52(),"schedule","DAILY","dailyTime",dailyTime.toString(),"timezone",ZONE.getId(),
            "eligible",d.count("SELECT COUNT(*) FROM customer_profile WHERE phone IS NOT NULL AND phone<>''"),
            "scheduled",d.count("SELECT COUNT(*) FROM ku52_sync_job j JOIN customer_profile p ON p.id=j.customer_profile_id WHERE p.phone IS NOT NULL AND p.phone<>''"),
            "due",d.count("SELECT COUNT(*) FROM ku52_sync_job j JOIN customer_profile p ON p.id=j.customer_profile_id WHERE p.phone IS NOT NULL AND p.phone<>'' AND j.next_due<=? AND j.lease_until<=?",epoch,epoch),
            "running",d.count("SELECT COUNT(*) FROM ku52_sync_job WHERE lease_until>?",epoch),
            "lastSuccessCount",d.count("SELECT COUNT(*) FROM ku52_sync_job WHERE last_success<>''")));
        result.put("failed",d.count("SELECT COUNT(*) FROM ku52_sync_job WHERE state='ERROR'"));
        result.put("historyDeferred",d.count("SELECT COUNT(*) FROM ku52_sync_diagnostics WHERE history_error<>''"));
        return result;
    }
    void touch(String customer){
        if(!enabled())return;
        tx.executeWithoutResult(status->{
            new BookingLocks(d).acquire(LOCKS);
            if(d.count("SELECT COUNT(*) FROM customer_profile WHERE id=? AND phone IS NOT NULL AND phone<>''",customer)==0)return;
            if(d.count("SELECT COUNT(*) FROM ku52_sync_job WHERE customer_profile_id=?",customer)==0)
                insertJob(customer);
            // A first interactive lookup must not wait behind the entire daily import.
            // Only untouched jobs are promoted; refresh polling never retries failures
            // or replaces a live lease / an already successful daily schedule.
            d.update("UPDATE ku52_sync_job SET next_due=-1 WHERE customer_profile_id=? AND state='WAITING' AND last_attempt='' AND last_success='' AND next_due=0 AND lease_until<=?",customer,System.currentTimeMillis());
        });
    }
    Map<String,Object> status(String customer){
        if(!enabled())return Map.of("enabled",false,"state","NOT_CONFIGURED","intervalSeconds",interval);
        if(d.count("SELECT COUNT(*) FROM customer_profile WHERE id=? AND phone IS NOT NULL AND phone<>''",customer)==0)return Map.of("enabled",true,"state","PHONE_REQUIRED","intervalSeconds",interval,"stale",true);
        var rows=d.rows("SELECT j.state,j.last_attempt,j.last_success,j.last_error,j.history_complete,j.next_due,COALESCE(h.history_last_success,'') history_last_success,COALESCE(h.history_error,'') history_error FROM ku52_sync_job j LEFT JOIN ku52_sync_diagnostics h ON h.customer_profile_id=j.customer_profile_id WHERE j.customer_profile_id=?",customer);
        var result=new LinkedHashMap<String,Object>();if(!rows.isEmpty())result.putAll(rows.get(0));else result.put("state","WAITING");
        result.put("enabled",true);result.put("intervalSeconds",interval);
        result.put("automatic",source.ku52());result.put("schedule","DAILY");result.put("dailyTime",dailyTime.toString());result.put("timezone",ZONE.getId());
        if(result.remove("nextDue") instanceof Number due){
            result.put("priorityQueued",due.longValue()<0&&!"SYNCING".equals(str(result,"state")));
            if(due.longValue()>0)result.put("nextSyncAt",Instant.ofEpochMilli(due.longValue()).atZone(ZONE).toOffsetDateTime().toString());
        }
        String last=str(result,"lastSuccess");result.put("stale",last.isBlank()||OffsetDateTime.parse(last).plusSeconds(interval*2L).isBefore(OffsetDateTime.now(ZONE)));
        result.put("historyState",!str(result,"historyError").isBlank()?"ERROR":str(result,"historyLastSuccess").isBlank()?"WAITING":"READY");
        return result;
    }
    Map<String,Object> requestRefresh(String customer){
        touch(customer);
        if(!enabled())return status(customer);
        tx.executeWithoutResult(status->{
            new BookingLocks(d).acquire(LOCKS);
            var rows=d.rows("SELECT lease_until,last_attempt FROM ku52_sync_job WHERE customer_profile_id=?",customer);
            if(rows.isEmpty())return;
            var row=rows.get(0);String attempted=str(row,"lastAttempt");
            if(((Number)row.get("leaseUntil")).longValue()>System.currentTimeMillis())return;
            // Repeated refresh clicks must not hammer the upstream account or starve other customers.
            if(!attempted.isBlank()&&OffsetDateTime.parse(attempted).plusSeconds(30).isAfter(OffsetDateTime.now(ZONE)))return;
            d.update("UPDATE ku52_sync_job SET next_due=-1 WHERE customer_profile_id=?",customer);
        });
        return status(customer);
    }
    Map<String,Object> claim(){
        enqueueCustomers();
        return tx.execute(status->{
            new BookingLocks(d).acquire(LOCKS);
            long epoch=System.currentTimeMillis();
            // Daily due times survive restarts. A stopped worker catches up automatically,
            // and imported customers do not need a page visit or WeChat login to enter the queue.
            var candidates=d.rows("SELECT j.customer_profile_id,p.phone,p.external_id FROM ku52_sync_job j JOIN customer_profile p ON p.id=j.customer_profile_id WHERE j.next_due<=? AND j.lease_until<=? AND p.phone IS NOT NULL AND p.phone<>'' ORDER BY j.next_due,j.customer_profile_id LIMIT 1",epoch,epoch);
            if(candidates.isEmpty())return Map.of("job",Map.of());
            var row=candidates.get(0);String customer=str(row,"customerProfileId"),lease=id();
            d.update("UPDATE ku52_sync_job SET state='SYNCING',lease_until=?,lease_token=?,last_attempt=? WHERE customer_profile_id=?",epoch+900_000L,lease,now(),customer);
            row.put("leaseToken",lease);return Map.of("job",row);
        });
    }
    long amount(Map<String,Object> row,String key){
        try{long n=new java.math.BigDecimal(str(row,key)).longValueExact();if(n<0||n>MemberWallets.MAX_FEN)throw new IllegalArgumentException();return n;}catch(Exception e){throw error(400,"同步金额必须是非负整数分。");}
    }
    @SuppressWarnings("unchecked") List<Map<String,Object>> rows(Map<String,Object> in,String key,int max){
        if(!(in.get(key) instanceof List<?> list)||list.size()>max)throw error(400,"同步集合不正确："+key);
        var result=new ArrayList<Map<String,Object>>();for(Object item:list){if(!(item instanceof Map<?,?>))throw error(400,"同步记录不正确。");result.add(d.object(item));}return result;
    }
    String observed(Map<String,Object> in){
        try{var date=OffsetDateTime.parse(text(in,"observedAt",1,40)).atZoneSameInstant(ZONE).toOffsetDateTime();if(date.isAfter(OffsetDateTime.now(ZONE).plusMinutes(5))||date.isBefore(OffsetDateTime.now(ZONE).minusMinutes(30)))throw new IllegalArgumentException();return date.toString();}catch(Exception e){throw error(400,"源数据采集时间不正确，请重新采集。");}
    }
    private String bookingStore(String scope){
        return HQ_SCOPE.equals(scope)?null:str(d.one("SELECT id FROM store WHERE id=?",scope),"id");
    }
    private List<Map<String,Object>> snapshotMatches(String table,String referenceColumn,String key,String reference,String store){
        // NULL is the dedicated HQ scope. The shared snapshot lock serializes the
        // natural-key checks (SQL UNIQUE allows multiple NULL store IDs).
        String select="SELECT id,customer_profile_id FROM "+table+" WHERE source_key=? OR ("+referenceColumn+"=? AND store_id";
        return store==null?d.rows(select+" IS NULL)",key,reference):d.rows(select+"=?)",key,reference,store);
    }
    Map<String,Object> complete(Map<String,Object> in){
        String customer=text(in,"customerProfileId",1,64),lease=text(in,"leaseToken",1,64),state=text(in,"state",1,24);
        if(!Set.of("READY","NO_MATCH","LOGIN_REQUIRED","ERROR").contains(state))throw error(400,"同步状态不正确。");
        return tx.execute(status->{
            MemberMatching.lock(d);
            new BookingLocks(d).acquire(LOCKS);
            var job=d.one("SELECT * FROM ku52_sync_job WHERE customer_profile_id=? FOR UPDATE",customer);
            if(!lease.equals(str(job,"leaseToken"))||((Number)job.get("leaseUntil")).longValue()<System.currentTimeMillis())throw error(409,"同步任务租约已失效，请重新领取。");
            if(!state.equals("READY")){
                long due=state.equals("NO_MATCH")?nextDaily(Instant.now()).toEpochMilli():System.currentTimeMillis()+(state.equals("LOGIN_REQUIRED")?Math.max(1800,retrySeconds):retrySeconds)*1000L;
                d.update("UPDATE ku52_sync_job SET state=?,next_due=?,lease_until=0,lease_token='',last_error=? WHERE customer_profile_id=?",state,due,diagnostic(in,"errorCode",state),customer);
                return Map.of("state",state,"preserved",true);
            }
            var profile=d.one("SELECT phone FROM customer_profile WHERE id=?",customer);
            if(!str(profile,"phone").equals(text(in,"phone",1,32)))throw error(409,"采集手机号与已验证客户不一致。");
            String at=observed(in);var cards=rows(in,"cards",200);var orders=rows(in,"orders",5000);
            if(in.containsKey("ordersComplete")&&!(in.get("ordersComplete") instanceof Boolean))throw error(400,"消费记录完整标记不正确。");
            if(in.containsKey("ordersPartial")&&!(in.get("ordersPartial") instanceof Boolean))throw error(400,"消费记录部分成功标记不正确。");
            boolean ordersComplete=!in.containsKey("ordersComplete")||bool(in,"ordersComplete");
            boolean ordersPartial=bool(in,"ordersPartial");
            String historyError=ordersComplete?"":diagnostic(in,"historyError","SOURCE_ORDER_INVALID");
            boolean hasOrders=!orders.isEmpty();
            if((!ordersComplete&&(bool(in,"historyComplete")||hasOrders!=ordersPartial))||(ordersComplete&&(ordersPartial||!str(in,"historyError").isBlank())))throw error(400,"消费记录与分流状态不一致。");
            if(!bool(in,"cardsComplete")||integer(in,"cardCount",-1)!=cards.size())throw error(400,"卡数量未核对完整，保留上次余额。");
            long total=amount(in,"sourceTotalFen"),sum=0;var seen=new HashSet<String>();var references=new HashSet<List<String>>();
            for(var card:cards){
                String key=text(card,"sourceKey",1,100),scope=text(card,"storeId",1,64),number=text(card,"cardNumber",1,100);
                String store=bookingStore(scope);
                if(!seen.add(key)||!references.add(List.of(Objects.toString(store,HQ_SCOPE),number)))throw error(409,"源卡重复，不能重复计入余额。");
                long balance=amount(card,"balanceFen");sum=Math.addExact(sum,balance);
                int discount=integer(card,"discount",100);if(discount<0||discount>100)throw error(400,"折扣不正确。");
                var old=snapshotMatches("ku52_member_card","card_number",key,number,store);
                if(old.size()>1||old.stream().anyMatch(r->!customer.equals(str(r,"customerProfileId"))))throw error(409,"源卡关联存在冲突，请人工核对。");
                String cid=old.isEmpty()?"ku52-"+id():str(old.get(0),"id");
                if(!old.isEmpty())d.update("DELETE FROM ku52_member_card WHERE id=?",cid);
                d.update("INSERT INTO ku52_member_card VALUES(?,?,?,?,?,?,?,?,?,?,?)",cid,customer,key,store,text(card,"memberNumber",1,100),number,text(card,"label",1,80),balance,discount,text(card,"validity",0,100),at);
            }
            if(sum!=total)throw error(409,"逐卡余额之和与源账户总额不符，保留上次余额。");
            // Full card snapshots may retire missing cards; failed/partial runs never reach this point.
            for(var old:d.rows("SELECT id,source_key FROM ku52_member_card WHERE customer_profile_id=?",customer))if(!seen.contains(str(old,"sourceKey")))d.update("DELETE FROM ku52_member_card WHERE id=?",old.get("id"));
            seen.clear();references.clear();
            for(var order:orders){
                String key=text(order,"sourceKey",1,100),scope=text(order,"storeId",1,64),ref=text(order,"referenceNo",1,100);
                String store=bookingStore(scope);
                if(!seen.add(key)||!references.add(List.of(Objects.toString(store,HQ_SCOPE),ref)))throw error(409,"源消费记录重复。");
                String business;try{business=OffsetDateTime.parse(text(order,"businessAt",1,40)).atZoneSameInstant(ZONE).toOffsetDateTime().toString();if(OffsetDateTime.parse(business).isAfter(OffsetDateTime.now(ZONE).plusMinutes(5)))throw new IllegalArgumentException();}catch(Exception e){throw error(400,"源消费时间不正确。");}
                String os=text(order,"status",1,16);if(!Set.of("RECORDED","VOIDED","REVERSED").contains(os))throw error(400,"源消费状态待核实。");
                var old=snapshotMatches("ku52_consumption_record","reference_no",key,ref,store);
                if(old.size()>1||old.stream().anyMatch(r->!customer.equals(str(r,"customerProfileId"))))throw error(409,"源订单关联存在冲突，请人工核对。");
                String oid=old.isEmpty()?"ku52-"+id():str(old.get(0),"id");if(!old.isEmpty())d.update("DELETE FROM ku52_consumption_record WHERE id=?",oid);
                d.update("INSERT INTO ku52_consumption_record VALUES(?,?,?,?,?,?,?,?,?,?)",oid,customer,key,store,ref,text(order,"projectName",1,120),amount(order,"paidFen"),business,os,at);
            }
            // Missing source orders do not imply deletion. Retain previous pages and immutable local ledgers.
            d.update("UPDATE ku52_sync_job SET state='READY',next_due=?,lease_until=0,lease_token='',last_success=?,last_error='',source_total_fen=?,history_complete=? WHERE customer_profile_id=?",nextDaily(Instant.now()).toEpochMilli(),at,total,bool(in,"historyComplete"),customer);
            // Partial history rows pass the same ownership/amount/time validation
            // above. Keep the warning and prior rows, but record successful reads.
            boolean historyUpdated=ordersComplete||ordersPartial;
            d.update("INSERT INTO ku52_sync_diagnostics(customer_profile_id,history_last_success,history_error) VALUES(?,?,?) ON DUPLICATE KEY UPDATE history_last_success=CASE WHEN ? THEN ? ELSE history_last_success END,history_error=?",customer,historyUpdated?at:"",historyError,historyUpdated,at,historyError);
            if(promoteMembershipLocked(customer))MemberMatching.refreshAfterImport(d,Set.of(str(profile,"phone")));
            return Map.of("state","READY","cards",cards.size(),"orders",orders.size());
        });
    }
    List<Map<String,Object>> accounts(String customer,String store){return accounts(customer,store,false);}
    List<Map<String,Object>> accounts(String customer,String store,boolean sourceOnly){
        var args=new ArrayList<Object>(List.of(HQ_SCOPE,HQ_NAME,customer));String filter="";
        if(HQ_SCOPE.equals(store))filter=" AND c.store_id IS NULL";
        else if(!store.isBlank()){filter=" AND c.store_id=?";args.add(store);}
        return d.rows("SELECT c.id,COALESCE(c.store_id,?) store_id,COALESCE(s.name,?) store_name,c.member_number,c.card_number,c.label,c.balance_fen,c.discount,c.validity,c.source_updated_at updated_at,c.source_updated_at opening_as_of,1 version,'KU52' source FROM ku52_member_card c LEFT JOIN store s ON s.id=c.store_id WHERE c.customer_profile_id=?"+filter+(sourceOnly?"":" AND NOT EXISTS(SELECT 1 FROM member_wallet w WHERE w.customer_profile_id=c.customer_profile_id AND w.store_id=c.store_id AND (w.external_account=c.card_number OR w.external_account=c.source_key))")+" ORDER BY store_name,c.card_number",args.toArray());
    }
}
