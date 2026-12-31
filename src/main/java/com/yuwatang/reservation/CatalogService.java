package com.yuwatang.reservation;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import static com.yuwatang.reservation.Data.*;

@Service
public class CatalogService {
    final Data d; final BookingLocks locks;
    private final com.github.benmanes.caffeine.cache.Cache<String,String> publicSite = com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(1).expireAfterWrite(java.time.Duration.ofSeconds(3)).build();
    CatalogService(Data d,BookingLocks locks){this.d=d;this.locks=locks;}
    void invalidateSite(){
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive())
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){@Override public void afterCommit(){clearSite();}});
        else clearSite();
    }
    private synchronized void clearSite(){publicSite.invalidateAll();}
    synchronized Map<String,Object> site(){return d.object(publicSite.get("site",key->d.stringify(buildSite())));}
    Map<String,Object> buildSite(){
        var row=d.one("SELECT * FROM site_config WHERE id='brand'");var site=d.object(row.get("publishedJson"));site.put("version",row.get("revision"));
        site.put("about",AboutContent.read(site));
        var overrides=d.rows("SELECT * FROM store_service");var brand=collection(site,"services");
        site.put("stores",d.rows("SELECT * FROM store WHERE enabled=TRUE ORDER BY name").stream().map(s->{var profile=d.object(s.get("profileJson"));profile.put("services",mergeServices(s,brand,overrides.stream().filter(o->str(s,"id").equals(str(o,"storeId"))).toList(),true));return profile;}).toList());
        site.remove("assetLibrary");site.remove("sharedLookupEnabled");return site;
    }
    @SuppressWarnings("unchecked") List<Map<String,Object>> collection(Map<String,Object> site,String key){return (List<Map<String,Object>>)site.getOrDefault(key,List.of());}
    Map<String,Object> store(String id){return d.one("SELECT * FROM store WHERE id=?",id);}
    Map<String,Object> rules(String storeId){return d.object(store(storeId).get("rulesJson"));}
    Map<String,Object> service(String id){return collection(site(),"services").stream().filter(s->id.equals(str(s,"id"))&&bool(s,"enabled")).findFirst().orElseThrow(()->error(400,"该项目暂未开放预约。"));}
    List<Map<String,Object>> brandServices(){return collection(d.object(d.one("SELECT published_json FROM site_config WHERE id='brand'").get("publishedJson")),"services");}
    List<Map<String,Object>> storeServices(String storeId,boolean publicOnly){
        return mergeServices(store(storeId),brandServices(),d.rows("SELECT * FROM store_service WHERE store_id=?",storeId),publicOnly);
    }
    List<Map<String,Object>> mergeServices(Map<String,Object> store,List<Map<String,Object>> brand,List<Map<String,Object>> overrides,boolean publicOnly){
        String storeId=str(store,"id");var profile=d.object(store.get("profileJson"));var disabled=d.strings(profile.get("disabledServiceIds"));List<Map<String,Object>> result=new ArrayList<>();
        // Independent stores expose only their own records, including after HQ adds
        // or disables a brand template. Existing stores keep inheritance by default.
        for(var base:"INDEPENDENT".equals(str(profile,"catalogMode"))?List.<Map<String,Object>>of():brand){
            String sid=str(base,"id");var override=overrides.stream().filter(o->sid.equals(str(o,"serviceId"))&&!bool(o,"custom")).findFirst();
            var s=new LinkedHashMap<>(base);boolean brandEnabled=bool(base,"enabled");
            if(override.isPresent())s.putAll(d.object(override.get().get("profileJson")));else s.put("enabled",brandEnabled&&!disabled.contains(sid));
            s.put("enabled",brandEnabled&&bool(s,"enabled"));s.put("id",sid);s.put("storeId",storeId);
            s.put("source","BRAND");s.put("brandEnabled",brandEnabled);s.put("overridden",override.isPresent());s.put("version",override.map(o->integer(o,"revision",0)).orElse(0));result.add(s);
        }
        for(var row:overrides)if(bool(row,"custom")){var s=d.object(row.get("profileJson"));s.put("id",row.get("serviceId"));s.put("storeId",storeId);s.put("source","STORE");s.put("brandEnabled",true);s.put("overridden",true);s.put("version",row.get("revision"));result.add(s);}
        return result.stream().filter(s->!publicOnly||bool(s,"enabled")).sorted(Comparator.comparingInt(s->integer(s,"sortOrder",0))).map(s->{if(publicOnly){s.remove("version");s.remove("overridden");}return s;}).toList();
    }
    Map<String,Object> storeService(String storeId,String serviceId){return storeServices(storeId,true).stream().filter(s->serviceId.equals(str(s,"id"))).findFirst().orElseThrow(()->error(400,"本门店暂未开放该项目，请重新选择。"));}
    @Transactional public List<Map<String,Object>> saveStoreServices(Admin a,String storeId,Object changes){
        a.store(storeId);locks.acquire("store:"+storeId);invalidateSite();d.one("SELECT id FROM store WHERE id=? FOR UPDATE",storeId);
        if(!(changes instanceof List<?> items)||items.size()>200)throw error(400,"请提交项目列表，一次最多保存200项。");
        var seen=new HashSet<String>();
        for(var item:items){
            if(!(item instanceof Map<?,?>))throw error(400,"项目格式不正确。");
            var input=d.object(item);String sid=str(input,"id");
            if(!sid.isBlank()&&!seen.add(sid))throw error(400,"同一项目不能重复提交。");
            saveStoreService(a,storeId,sid,input);
        }
        return storeServices(storeId,false);
    }
    @Transactional public Map<String,Object> saveStoreService(Admin a,String storeId,String serviceId,Map<String,Object> input){
        a.store(storeId);locks.acquire("store:"+storeId);invalidateSite();d.one("SELECT id FROM store WHERE id=? FOR UPDATE",storeId);boolean create=serviceId.isBlank();Map<String,Object> previous=null;
        if(!create){previous=storeServices(storeId,false).stream().filter(s->serviceId.equals(str(s,"id"))).findFirst().orElseThrow(()->error(404,"本店项目不存在。"));if(integer(input,"version",-1)!=integer(previous,"version",0))throw error(409,"项目已被其他人更新，请刷新后再保存。");}
        String sid=create?"svc-"+id():serviceId;boolean custom=create||"STORE".equals(str(previous,"source"));
        Map<String,Object> p=previous==null?new LinkedHashMap<>():new LinkedHashMap<>(previous);
        for(String key:List.of("id","storeId","source","brandEnabled","overridden","version"))p.remove(key);
        for(String field:List.of("name","english","subtitle","category","duration","image","tag","description"))p.put(field,text(input,field,field.equals("name")?1:0,field.equals("description")?3000:field.equals("image")?300:100));
        for(String key:ServiceContentFields.IMPORT_COLUMNS)if(input.containsKey(key))p.put(key,ServiceContentFields.list(key,input.get(key)));
        p.putIfAbsent("steps",List.of());
        int order=integer(input,"sortOrder",0);if(order<0||order>9999)throw error(400,"排序应为0至9999。");p.put("sortOrder",order);p.put("enabled",bool(input,"enabled"));AdminService.safeImages(p);
        if(!custom&&bool(input,"enabled")&&!bool(previous,"brandEnabled"))throw error(409,"总部已停用该品牌项目，请先由总部开放。");
        int version=previous==null?1:integer(previous,"version",0)+1;
        if(previous==null)d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)",storeId,sid,custom,d.stringify(p),version,now());
        else if(version==1)d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)",storeId,sid,custom,d.stringify(p),version,now());
        else d.update("UPDATE store_service SET profile_json=?,revision=?,updated_at=? WHERE store_id=? AND service_id=?",d.stringify(p),version,now(),storeId,sid);
        d.audit(a,storeId,"service.save",sid,(create?"新增本店项目：":"更新本店项目：")+str(p,"name"));
        return storeServices(storeId,false).stream().filter(s->sid.equals(str(s,"id"))).findFirst().orElseThrow();
    }
    List<Map<String,Object>> therapists(String storeId,boolean publicOnly){
        store(storeId);
        return therapistProfiles(d.rows("SELECT t.*,s.name store_name FROM therapist t JOIN store s ON s.id=t.store_id WHERE t.store_id=? ORDER BY t.name,t.id",storeId),publicOnly);
    }
    List<Map<String,Object>> allTherapists(){
        return therapistProfiles(d.rows("SELECT t.*,s.name store_name FROM therapist t JOIN store s ON s.id=t.store_id ORDER BY s.name,t.name,t.id"),false);
    }
    private List<Map<String,Object>> therapistProfiles(List<Map<String,Object>> rows,boolean publicOnly){
        return rows.stream()
            .filter(t->!publicOnly||bool(t,"enabled"))
            .map(t->{
                var profile=d.object(t.get("profileJson"));
                // Ownership and identity come from relational records, never editable profile JSON.
                for(String key:List.of("id","name","enabled","storeId"))profile.put(key,t.get(key));
                profile.put("storeName",str(t,"storeName"));
                return profile;
            }).filter(t->!bool(t,"deleted")).filter(t->!publicOnly||bool(t,"showOnClient")).toList();
    }
    void guard(String... resources){locks.acquire(resources);}
    void guard(Collection<String> resources){locks.acquire(resources);}
    void bookingLock(){d.one("SELECT * FROM app_setting WHERE setting_key='bookingLock' FOR UPDATE");}
    int used(String store,String date,String time,String excluding){return d.count("SELECT COALESCE(SUM(headcount),0) FROM appointment WHERE store_id=? AND booking_date=? AND start_time=? AND status IN ('PENDING','CONFIRMED','ARRIVED') AND id<>?",store,date,time,excluding==null?"":excluding);}
    int capacity(String store,String date,String time,Map<String,Object> rules){return capacity(date,time,rules,d.rows("SELECT * FROM slot_override WHERE store_id=? AND booking_date=? ORDER BY start_time",store,date));}
    int capacity(String date,String time,Map<String,Object> rules,List<Map<String,Object>> overrides){
        if(d.strings(rules.get("closedDates")).contains(date))return 0;
        int cap=integer(rules,"capacity",4);
        LocalTime slot=LocalTime.parse(time);
        for(var o:overrides){
            String start=str(o,"startTime"),end=str(o,"endTime");
            boolean applies="*".equals(start)||time.equals(start);
            if(!applies&&!end.isBlank())try{applies=!slot.isBefore(LocalTime.parse(start))&&slot.isBefore(LocalTime.parse(end));}catch(DateTimeException ignored){applies=false;}
            if(applies){if(bool(o,"closed"))return 0;cap=integer(o,"capacity",cap);}
        }
        return cap;
    }
    boolean scheduleClosed(String store,String date,String time,Map<String,Object> rules){
        if(d.strings(rules.get("closedDates")).contains(date))return true;
        for(var o:d.rows("SELECT start_time,end_time,closed FROM slot_override WHERE store_id=? AND booking_date=? AND closed=TRUE ORDER BY start_time",store,date)){
            String start=str(o,"startTime"),end=str(o,"endTime");if(start.equals("*")||time.equals(start))return true;
            if(!end.isBlank())try{LocalTime slot=LocalTime.parse(time);if(!slot.isBefore(LocalTime.parse(start))&&slot.isBefore(LocalTime.parse(end)))return true;}catch(DateTimeException ignored){}
        }
        return false;
    }
    LocalDate date(String value,Map<String,Object> rules){try{LocalDate date=LocalDate.parse(value);LocalDate today=LocalDate.now(ZONE);if(date.isBefore(today)||date.isAfter(today.plusDays(integer(rules,"advanceDays",7))))throw error(400,"请选择开放预约范围内的日期。");return date;}catch(java.time.format.DateTimeParseException e){throw error(400,"日期格式不正确。");}}
    void checkSlot(String store,String date,String time,int headcount,String excluding){var s=store(store);var profile=d.object(s.get("profileJson"));if(!bool(s,"enabled")||!bool(profile,"onlineBooking"))throw error(400,"该门店请电话咨询预约。");var r=rules(store);LocalDate day=date(date,r);LocalTime start;try{start=LocalTime.parse(time);}catch(Exception e){throw error(400,"请选择预约开始时间。");}LocalTime open=LocalTime.parse(str(r,"opens")),close=LocalTime.parse(str(r,"closes"));if(start.isBefore(open)||!start.isBefore(close)||Duration.between(open,start).toMinutes()%integer(r,"interval",15)!=0)throw error(400,"该开始时段未开放。");if(day.atTime(start).isBefore(LocalDateTime.now(ZONE).plusMinutes(integer(r,"minLeadMinutes",30))))throw error(400,"该时段已过预约截止时间，请选择其他时段。");if(headcount<1||headcount>integer(r,"maxHeadcount",4))throw error(400,"预约人数超出本店限制。");int remaining=capacity(store,date,time,r)-used(store,date,time,excluding);if(remaining<headcount)throw error(409,"该时段剩余名额不足，请重新选择。");}
    Map<String,Object> slots(String store,String day){return slots(store,day,null);}
    // The caller must check appointment ownership before excluding its occupied seats.
    Map<String,Object> slots(String store,String day,String excluding){
        var s=store(store);var r=d.object(s.get("rulesJson"));LocalDate date=date(day,r);
        LocalTime open=LocalTime.parse(str(r,"opens")),close=LocalTime.parse(str(r,"closes"));
        var profile=d.object(s.get("profileJson"));var cutoff=LocalDateTime.now(ZONE).plusMinutes(integer(r,"minLeadMinutes",30));
        Map<String,Integer> occupied=new HashMap<>();
        for(var row:d.rows("SELECT start_time,SUM(headcount) occupied FROM appointment WHERE store_id=? AND booking_date=? AND status IN ('PENDING','CONFIRMED','ARRIVED') AND id<>? GROUP BY start_time",store,day,excluding==null?"":excluding))occupied.put(str(row,"startTime"),integer(row,"occupied",0));
        var overrides=d.rows("SELECT * FROM slot_override WHERE store_id=? AND booking_date=? ORDER BY start_time",store,day);
        List<Map<String,Object>> slots=new ArrayList<>();
        // Integer minutes do not wrap to midnight when a final interval passes the closing time.
        for(int minute=open.toSecondOfDay()/60;minute<close.toSecondOfDay()/60;minute+=integer(r,"interval",15)){
            LocalTime time=LocalTime.ofSecondOfDay(minute*60L);String t=time.toString();
            int used=occupied.getOrDefault(t,0),cap=capacity(day,t,r,overrides);
            slots.add(Map.of("time",t,"capacity",cap,"used",used,"remaining",Math.max(0,cap-used),"available",!date.atTime(time).isBefore(cutoff)&&cap>used&&bool(profile,"onlineBooking")&&bool(s,"enabled")));
        }
        return Map.of("date",day,"storeId",store,"slots",slots,"rules",r);
    }
    List<Map<String,Object>> slotOverrides(String store){store(store);return d.rows("SELECT booking_date,start_time,end_time,capacity,closed FROM slot_override WHERE store_id=? AND booking_date>=? ORDER BY booking_date,start_time",store,LocalDate.now(ZONE).toString());}
    @Transactional public Map<String,Object> saveRules(Admin a,String store,Map<String,Object> input){a.store(store);locks.acquire("store:"+store);Map<String,Object> r=new LinkedHashMap<>();try{LocalTime o=LocalTime.parse(text(input,"opens",5,5)),c=LocalTime.parse(text(input,"closes",5,5));if(!o.isBefore(c))throw error(400,"营业结束时间必须晚于开始时间。");r.put("opens",o.toString());r.put("closes",c.toString());}catch(java.time.format.DateTimeParseException e){throw error(400,"营业时间格式应为 HH:mm。");}int interval=integer(input,"interval",15);if(!Set.of(15,30,60).contains(interval))throw error(400,"间隔仅支持15、30、60分钟。");r.put("interval",interval);String[] keys={"capacity","advanceDays","minLeadMinutes","cancelHours","maxHeadcount","phoneOpenLimit","remindMinutes"};int[] defaults={4,7,30,2,4,3,15},mins={1,1,0,0,1,1,1},maxs={100,90,1440,72,20,20,1440};for(int i=0;i<keys.length;i++){int n=integer(input,keys[i],defaults[i]);if(n<mins[i]||n>maxs[i])throw error(400,"规则数值超出范围："+keys[i]);r.put(keys[i],n);}var dates=d.strings(input.get("closedDates"));for(String v:dates)try{LocalDate.parse(v);}catch(DateTimeException e){throw error(400,"休店日期格式应为 YYYY-MM-DD。");}r.put("closedDates",dates);
        var existingRules=rules(store);
        for(var o:slotOverrides(store)){
            String day=str(o,"bookingDate"),time=str(o,"startTime");
            if(dates.contains(day)&&!d.strings(existingRules.get("closedDates")).contains(day))throw error(409,day+" 已有临时安排，请先删除该日的临时安排，再设置整日休店。");
        }
        for(var b:d.rows("SELECT booking_date,start_time,SUM(headcount) used FROM appointment WHERE store_id=? AND booking_date>=? AND status IN ('PENDING','CONFIRMED','ARRIVED') GROUP BY booking_date,start_time",store,LocalDate.now(ZONE).toString())){LocalTime time=LocalTime.parse(str(b,"startTime")),open=LocalTime.parse(str(r,"opens")),close=LocalTime.parse(str(r,"closes"));String day=str(b,"bookingDate"),timeText=str(b,"startTime");if(dates.contains(day)||scheduleClosed(store,day,timeText,r)||integer(b,"used",0)>capacity(store,day,timeText,r)||time.isBefore(open)||!time.isBefore(close)||Duration.between(open,time).toMinutes()%interval!=0)throw error(409,"新规则会影响已有预约，请先人工处理相关预约。");}
        d.update("UPDATE store SET rules_json=? WHERE id=?",d.stringify(r),store);d.audit(a,store,"rules.update",store,"更新时段规则");return r;
    }
    boolean validStartTime(String time,Map<String,Object> rules){
        try{LocalTime start=LocalTime.parse(time),open=LocalTime.parse(str(rules,"opens")),close=LocalTime.parse(str(rules,"closes"));return time.equals(start.toString())&&!start.isBefore(open)&&start.isBefore(close)&&Duration.between(open,start).toMinutes()%integer(rules,"interval",15)==0;}catch(DateTimeException e){return false;}
    }
    String nextSlotTime(String time,Map<String,Object> rules){try{LocalTime next=LocalTime.parse(time).plusMinutes(integer(rules,"interval",15));return next.isAfter(LocalTime.parse(str(rules,"closes")))?str(rules,"closes"):next.toString();}catch(DateTimeException e){return "";}}
    String scheduleEndTime(Map<String,Object> input,String time,Map<String,Object> rules){
        String end=input.containsKey("endTime")?text(input,"endTime",5,5):nextSlotTime(time,rules);
        try{LocalTime start=LocalTime.parse(time),finish=LocalTime.parse(end),open=LocalTime.parse(str(rules,"opens")),close=LocalTime.parse(str(rules,"closes"));int interval=integer(rules,"interval",15);
            if(!end.equals(finish.toString())||!finish.isAfter(start)||finish.isAfter(close)||!finish.equals(close)&&Duration.between(open,finish).toMinutes()%interval!=0)throw error(400,"结束时间必须晚于开始时间，且位于营业时间间隔内。");
            return finish.toString();
        }catch(DateTimeException e){throw error(400,"预约结束时间格式应为 HH:mm。");}
    }
    String scheduleDate(Map<String,Object> input,String key,boolean future){
        String value=text(input,key,10,10);
        try{LocalDate date=LocalDate.parse(value);if(!value.equals(date.toString()))throw new DateTimeException("date");if(future&&(date.isBefore(LocalDate.now(ZONE))||date.isAfter(LocalDate.now(ZONE).plusDays(366))))throw error(400,"请选择今天起一年内的安排日期。");}catch(DateTimeException e){throw error(400,"安排日期格式应为 YYYY-MM-DD。");}
        return value;
    }
    Map<String,Object> expectedOverride(String store,String date,String time,Map<String,Object> body){
        var rows=d.rows("SELECT booking_date,start_time,end_time,capacity,closed FROM slot_override WHERE store_id=? AND booking_date=? AND start_time=?",store,date,time);
        if(rows.isEmpty())throw error(409,"该临时安排已被删除，请刷新后重试。");
        var row=rows.get(0);
        if(!body.containsKey("expectedCapacity")||!body.containsKey("expectedClosed")||integer(body,"expectedCapacity",-1)!=integer(row,"capacity",-2)||bool(body,"expectedClosed")!=bool(row,"closed")||body.containsKey("expectedEndTime")&&!Objects.equals(body.get("expectedEndTime"),Objects.toString(row.get("endTime"),"")))throw error(409,"临时安排已被其他工作人员修改，请刷新后重试。");
        return row;
    }
    void checkScheduleCapacity(String store,String date,Map<String,Object> rules,List<Map<String,Object>> overrides){
        for(var b:d.rows("SELECT start_time,SUM(headcount) used FROM appointment WHERE store_id=? AND booking_date=? AND status IN ('PENDING','CONFIRMED','ARRIVED') GROUP BY start_time",store,date)){
            String time=str(b,"startTime");
            if(capacity(date,time,rules,overrides)<integer(b,"used",0))throw error(409,"调整后名额少于已有生效预约人数，请先人工处理相关预约，不能静默减少接待名额。");
        }
    }
    @Transactional public void slotOverride(Admin a,String store,Map<String,Object> body){
        a.store(store);locks.acquire("store:"+store);var rules=rules(store);String date=scheduleDate(body,"date",true),time=text(body,"time",1,5);
        if(!time.equals("*")&&!validStartTime(time,rules))throw error(400,"请选择本店营业时间内的有效开始时段。");
        String end=time.equals("*")?"":scheduleEndTime(body,time,rules);
        int cap=integer(body,"capacity",integer(rules,"capacity",4));if(cap<0||cap>100)throw error(400,"名额范围为0至100。");boolean closed=bool(body,"closed");
        String originalDate=date,originalTime=time;boolean edit=body.containsKey("originalDate");
        if(edit){originalDate=scheduleDate(body,"originalDate",false);originalTime=text(body,"originalTime",1,5);expectedOverride(store,originalDate,originalTime,body);}
        var existing=d.rows("SELECT booking_date,start_time,end_time,capacity,closed FROM slot_override WHERE store_id=? AND booking_date=? ORDER BY start_time",store,date);
        final String oldDate=originalDate,oldTime=originalTime;
        var remaining=existing.stream().filter(o->!(date.equals(oldDate)&&str(o,"startTime").equals(oldTime))).toList();
        boolean newKey=edit&&(!date.equals(originalDate)||!time.equals(originalTime));
        if((newKey||(!edit&&bool(body,"createOnly")))&&existing.stream().anyMatch(o->time.equals(str(o,"startTime"))))throw error(409,"该日期和时段已有临时安排，请编辑已有记录，不要重复新增。");
        if(d.strings(rules.get("closedDates")).contains(date))throw error(409,date+" 已设置整日休店，请先在预约规则中移除该休店日期，再设置临时安排。");
        if(remaining.stream().anyMatch(o->time.equals("*")||"*".equals(str(o,"startTime"))||(!end.isBlank()&&overlaps(time,end,o,rules))))throw error(409,date+" 的临时安排时段重叠，请先编辑或删除冲突安排。");
        var after=new ArrayList<>(remaining);after.removeIf(o->time.equals(str(o,"startTime")));after.add(Map.of("startTime",time,"endTime",end,"capacity",cap,"closed",closed));
        checkScheduleCapacity(store,date,rules,after);
        if(edit&&!date.equals(originalDate)){
            var old=d.rows("SELECT start_time,end_time,capacity,closed FROM slot_override WHERE store_id=? AND booking_date=? ORDER BY start_time",store,originalDate);
            old.removeIf(o->originalTimeEquals(o,oldTime));checkScheduleCapacity(store,originalDate,rules,old);
        }
        if(edit)d.update("DELETE FROM slot_override WHERE store_id=? AND booking_date=? AND start_time=?",store,originalDate,originalTime);
        d.update("DELETE FROM slot_override WHERE store_id=? AND booking_date=? AND start_time=?",store,date,time);d.update("INSERT INTO slot_override(store_id,booking_date,start_time,end_time,capacity,closed) VALUES(?,?,?,?,?,?)",store,date,time,end,cap,closed);d.audit(a,store,"slots.update",date+" "+time+(end.isBlank()?"":"–"+end),"名额="+cap+",关闭="+closed);
    }
    private boolean overlaps(String start,String end,Map<String,Object> other,Map<String,Object> rules){
        String oldStart=str(other,"startTime"),oldEnd=str(other,"endTime");if(oldStart.equals("*"))return true;
        try{LocalTime from=LocalTime.parse(start),to=LocalTime.parse(end),otherFrom=LocalTime.parse(oldStart),otherTo=oldEnd.isBlank()?LocalTime.parse(nextSlotTime(oldStart,rules)):LocalTime.parse(oldEnd);return from.isBefore(otherTo)&&otherFrom.isBefore(to);}catch(DateTimeException e){return start.equals(oldStart);}
    }
    private boolean originalTimeEquals(Map<String,Object> row,String time){return time.equals(str(row,"startTime"));}
    @Transactional public Map<String,Object> deleteSlotOverride(Admin a,String store,Map<String,Object> body){
        a.store(store);locks.acquire("store:"+store);var rules=rules(store);String date=scheduleDate(body,"date",false),time=text(body,"time",1,5);
        expectedOverride(store,date,time,body);
        var remaining=d.rows("SELECT start_time,end_time,capacity,closed FROM slot_override WHERE store_id=? AND booking_date=? ORDER BY start_time",store,date);
        remaining.removeIf(o->time.equals(str(o,"startTime")));checkScheduleCapacity(store,date,rules,remaining);
        d.update("DELETE FROM slot_override WHERE store_id=? AND booking_date=? AND start_time=?",store,date,time);
        d.audit(a,store,"slots.delete",date+" "+time,"删除临时安排，恢复预约规则及仍保留的安排");return Map.of("deleted",true);
    }
    @Transactional public Map<String,Object> bulkCloseSlots(Admin a,Map<String,Object> body){
        if(!a.hq())throw error(403,"仅总部管理员可以批量调整全部门店的预约时段。");
        String date=scheduleDate(body,"date",true),scope=text(body,"scope",3,16),requestedStart=str(body,"startTime"),requestedEnd=str(body,"endTime");
        if(!Set.of("day","morning","afternoon","range","slot").contains(scope))throw error(400,"请选择有效的批量暂停范围。");int cap=0;boolean closed=true;
        var stores=d.rows("SELECT id,name FROM store ORDER BY id");if(stores.isEmpty())throw error(409,"当前没有可调整的门店。");
        locks.acquire(stores.stream().map(s->"store:"+str(s,"id")).toList());
        var changes=new ArrayList<Map<String,Object>>();var problems=new ArrayList<String>();
        for(var store:stores){String id=str(store,"id"),name=str(store,"name");var r=rules(id);String time="*",end="";
            try{if(scope.equals("morning")||scope.equals("afternoon")){LocalTime open=LocalTime.parse(str(r,"opens")),close=LocalTime.parse(str(r,"closes"));int interval=integer(r,"interval",15),slots=(int)Math.ceil(Duration.between(open,close).toMinutes()/(double)interval);LocalTime split=open.plusMinutes(((slots+1)/2)*interval);if(split.isAfter(close))split=close;if(scope.equals("morning")){time=open.toString();end=split.toString();}else{time=split.toString();end=close.toString();}if(!split.isAfter(open)&&scope.equals("morning")||!close.isAfter(split)&&scope.equals("afternoon"))throw error(400,"该门店营业时长不足以划分此半天。");}else if(scope.equals("range")){time=requestedStart;end=requestedEnd;}else if(scope.equals("slot")){time=requestedStart;end=nextSlotTime(time,r);}if(!scope.equals("day")&&(!validStartTime(time,r)||end.isBlank()))throw error(400,"时段不在营业规则内");if(scope.equals("range"))end=scheduleEndTime(Map.of("endTime",end),time,r);}catch(RuntimeException e){problems.add(name+"："+e.getMessage());continue;}
            if(d.strings(r.get("closedDates")).contains(date)){problems.add(name+"：该日已设置整日休店");continue;}
            var existing=d.rows("SELECT start_time,end_time,capacity,closed FROM slot_override WHERE store_id=? AND booking_date=? ORDER BY start_time",id,date);
            final String target=time,targetEnd=end;boolean conflict=existing.stream().anyMatch(o->{String from=str(o,"startTime"),to=str(o,"endTime");if(from.equals(target))return !Objects.equals(to,targetEnd);return target.equals("*")||from.equals("*")||!targetEnd.isBlank()&&overlaps(target,targetEnd,o,r);});
            if(conflict){problems.add(name+"：该日期已有重叠的临时安排");continue;}
            boolean hasBookings=d.rows("SELECT start_time FROM appointment WHERE store_id=? AND booking_date=? AND status IN ('PENDING','CONFIRMED','ARRIVED')",id,date).stream().anyMatch(b->{String booked=str(b,"startTime");if(target.equals("*"))return true;try{LocalTime value=LocalTime.parse(booked);return !value.isBefore(LocalTime.parse(target))&&value.isBefore(LocalTime.parse(targetEnd));}catch(DateTimeException e){return false;}});
            if(hasBookings){problems.add(name+"：所选暂停范围内已有预约，请先处理这些预约");continue;}
            var after=new ArrayList<>(existing);after.add(Map.of("startTime",time,"endTime",end,"capacity",cap,"closed",closed));
            try{checkScheduleCapacity(id,date,r,after);}catch(RuntimeException e){problems.add(name+"："+e.getMessage());continue;}
            changes.add(Map.of("id",id,"name",name,"time",time,"end",end));
        }
        if(!problems.isEmpty())throw error(409,"批量暂停未执行，请先处理以下门店："+String.join("；",problems));
        for(var change:changes){String id=str(change,"id"),end=str(change,"end"),time=str(change,"time");
            int updated=d.update("UPDATE slot_override SET end_time=?,capacity=0,closed=TRUE WHERE store_id=? AND booking_date=? AND start_time=?",end,id,date,time);
            if(updated==0)d.update("INSERT INTO slot_override(store_id,booking_date,start_time,end_time,capacity,closed) VALUES(?,?,?,?,0,TRUE)",id,date,time,end);
            d.audit(a,id,"slots.bulk-close",date+" "+time+(end.isBlank()?"":"–"+end),"总部批量暂停新预约；门店="+stores.size());
        }
        return Map.of("updated",changes.size(),"date",date,"scope",scope);
    }
}
