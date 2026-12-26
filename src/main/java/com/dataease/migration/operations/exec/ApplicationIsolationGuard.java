package com.dataease.migration.operations.exec;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import jakarta.servlet.Filter;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/** Loaded in the target DataEase JVM, without changing its application JAR or database jobs. */
public final class ApplicationIsolationGuard
        implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    public static final String ENDPOINT = "/__deops_guard";

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        context.addBeanFactoryPostProcessor(factory -> {
            if (factory.containsSingleton("deopsIsolationGuard")) return;
            // The vendor starter calls Scheduler.start() itself after its configured delay.
            BeanDefinitionRegistry registry = (BeanDefinitionRegistry) factory;
            for (String name : registry.getBeanDefinitionNames()) {
                var definition = registry.getBeanDefinition(name);
                if ("org.springframework.context.annotation.internalScheduledAnnotationProcessor".equals(name)
                        || "schedulerStarter".equals(definition.getFactoryMethodName())
                        || "com.fit2cloud.quartz.SchedulerStarter"
                                .equals(definition.getBeanClassName())) {
                    registry.removeBeanDefinition(name);
                }
            }
            GuardState state = new GuardState(context);
            context.addApplicationListener(event -> {
                if (event instanceof ApplicationReadyEvent ready && ready.getApplicationContext() == context)
                    state.checkDemoPool();
            });
            factory.addBeanPostProcessor(new PausedSchedulers(state));
            StatusServlet status = new StatusServlet(state);
            Filter filter = (request, response, chain) -> status.service(request, response);
            var registration = new FilterRegistrationBean<>(filter);
            registration.addUrlPatterns(ENDPOINT);
            registration.setOrder(Integer.MIN_VALUE);
            registration.setName("deopsIsolationGuard");
            factory.registerSingleton("deopsIsolationGuard", registration);
        });
    }

    public static final class PausedSchedulers implements BeanPostProcessor {
        private final GuardState state;
        PausedSchedulers(GuardState state) { this.state = state; }
        @Override
        public Object postProcessBeforeInitialization(Object bean, String name) {
            for (Class<?> type = bean.getClass(); type != null; type = type.getSuperclass()) {
                if ("org.springframework.scheduling.quartz.SchedulerFactoryBean".equals(type.getName())) {
                    try {
                        type.getMethod("setAutoStartup", boolean.class).invoke(bean, false);
                    } catch (ReflectiveOperationException error) {
                        throw new IllegalStateException("Cannot enforce scheduler standby", error);
                    }
                }
            }
            return bean;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String name) {
            for (Class<?> contract : bean.getClass().getInterfaces()) {
                if (!"org.quartz.Scheduler".equals(contract.getName())) continue;
                state.register(bean, contract);
                return Proxy.newProxyInstance(contract.getClassLoader(), new Class<?>[]{contract},
                        (proxy, method, args) -> {
                            if (List.of("start", "startDelayed", "triggerJob", "resumeJob",
                                    "resumeJobs", "resumeTrigger", "resumeTriggers", "resumeAll")
                                    .contains(method.getName())) {
                                throw new IllegalStateException("Operations acceptance keeps scheduling paused");
                            }
                            try {
                                return method.invoke(bean, args);
                            } catch (InvocationTargetException error) {
                                throw error.getCause();
                            }
                        });
            }
            return bean;
        }
    }

    /** In-memory grants deliberately expire when the native application restarts. */
    public static final class GuardState {
        static final String TOKEN_FILE = "/tmp/.deops-guard-token";
        static final String LISTENER = "deops-allowlist-v2";
        final ConfigurableApplicationContext context;
        final ObjectMapper json = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        final String epoch = UUID.randomUUID().toString();
        final String token;
        final Map<String, Object> schedulers = new TreeMap<>();
        volatile Set<String> allowed = Set.of();
        String grantId = "";
        final Set<String> guardPaused = new HashSet<>();
        final Object enginePoolLock = new Object();
        volatile String demoPool = "unchecked";

        GuardState(ConfigurableApplicationContext context) {
            this.context = context;
            byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            try {
                Path file = Path.of(TOKEN_FILE);
                // Never follow an existing symlink, including one left by another process.
                Files.deleteIfExists(file);
                Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
                Files.writeString(file, token);
            } catch (IOException error) { throw new IllegalStateException("Cannot create scheduler control capability", error); }
        }

        synchronized void register(Object scheduler, Class<?> contract) {
            try {
                String name = String.valueOf(call(scheduler, "getSchedulerName"));
                if (schedulers.putIfAbsent(name, scheduler) != null)
                    throw new IllegalStateException("Duplicate scheduler identity");
                Class<?> listener = Class.forName("org.quartz.TriggerListener", false, contract.getClassLoader());
                Object gate = Proxy.newProxyInstance(listener.getClassLoader(), new Class<?>[]{listener},
                        (proxy, method, args) -> {
                            if ("getName".equals(method.getName())) return LISTENER;
                            if ("vetoJobExecution".equals(method.getName())) {
                                try {
                                    Object detail = call(args[1], "getJobDetail");
                                    Object key = call(detail, "getKey");
                                    return !licensed(detail) || !allowed.contains(grant(name, scheduler, key));
                                } catch (Exception unsafe) { return true; }
                            }
                            if ("toString".equals(method.getName())) return LISTENER;
                            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                            if ("equals".equals(method.getName())) return proxy == args[0];
                            return null;
                        });
                Object manager = call(scheduler, "getListenerManager");
                Class<?> matcher = Class.forName("org.quartz.impl.matchers.EverythingMatcher", false, contract.getClassLoader());
                Object all = matcher.getMethod("allTriggers").invoke(null);
                invoke(manager, "addTriggerListener", gate, List.of(all));
                call(scheduler, "standby");
            } catch (Exception error) { throw new IllegalStateException("Cannot enforce scheduling allowlist", error); }
        }

        static Object call(Object target, String name, Object... args) throws Exception { return invoke(target, name, args); }
        static Object invoke(Object target, String name, Object... args) throws Exception {
            for (var method : target.getClass().getMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != args.length) continue;
                boolean matches = true;
                Class<?>[] types = method.getParameterTypes();
                for (int n = 0; n < args.length; n++)
                    if (args[n] != null && !types[n].isInstance(args[n])) matches = false;
                if (!matches) continue;
                try { return method.invoke(target, args); }
                catch (InvocationTargetException failure) {
                    if (failure.getCause() instanceof Exception error) throw error;
                    throw failure;
                }
            }
            throw new NoSuchMethodException(name);
        }

        private boolean missingPool(Object provider, String alias) throws Exception {
            ClassLoader loader = context.getClassLoader();
            Class<?> calcite = Class.forName("org.apache.calcite.jdbc.CalciteConnection", true, loader);
            Class<?> schemaPlus = Class.forName("org.apache.calcite.schema.SchemaPlus", true, loader);
            var connection = (java.sql.Connection) call(provider, "take");
            Object root = calcite.getMethod("getRootSchema").invoke(connection.unwrap(calcite));
            return schemaPlus.getMethod("getSubSchema", String.class).invoke(root, alias) == null;
        }

        // Only the original simple MySQL Demo sharing the engine's exact connection is eligible.
        // Never run a datasource check job or pass custom connection options to a driver.
        static boolean sharedDemo(com.fasterxml.jackson.databind.JsonNode demo,
                com.fasterxml.jackson.databind.JsonNode engine) {
            if (demo == null || engine == null || !demo.isObject() || !engine.isObject()) return false;
            for (var config : List.of(demo, engine)) {
                if (config.path("useSSH").asBoolean()
                        || !Set.of("", "hostname").contains(config.path("urlType").asText("").toLowerCase(Locale.ROOT)))
                    return false;
            }
            for (String field : List.of("host", "port", "dataBase", "username", "password")) {
                String value = engine.path(field).asText("");
                if (value.isBlank() || !value.equals(demo.path(field).asText(""))) return false;
            }
            var fields = demo.fieldNames();
            while (fields.hasNext()) {
                String field = fields.next();
                if (Set.of("host", "port", "dataBase", "username", "password").contains(field)) continue;
                if ("type".equals(field) && "mysql".equals(demo.path(field).asText())) continue;
                if (!"extraParams".equals(field)) return false;
                // V3 copies the application JDBC options into both built-in connections.
                // Never replay driver options from a customized Demo datasource.
                var extra = demo.path(field);
                if (extra.isNull() || extra.isTextual() && extra.asText().isBlank()) continue;
                if (!extra.isTextual() || !extra.equals(engine.path(field))) return false;
                for (String option : extra.asText().split("&", -1)) {
                    if (!option.matches("(autoReconnect|useUnicode|useSSL|allowPublicKeyRetrieval)=(true|false)"
                            + "|(characterEncoding|characterSetResults)=([Uu][Tt][Ff]-?8|utf8mb4)"
                            + "|zeroDateTimeBehavior=(CONVERT_TO_NULL|convertToNull)")) return false;
                }
            }
            return true;
        }

        void checkDemoPool() {
            // DataEase initializes Calcite schemas asynchronously. A saved Success status does
            // not establish that the schema is registered in this JVM after a cold start.
            final Long id = 985188400292302848L;
            final String alias = "s_a_" + id;
            try {
                Object provider = context.getBean("calciteProvider");
                if (!missingPool(provider, alias)) { demoPool = "present"; return; }
                ClassLoader loader = context.getClassLoader();
                Object manager = context.getBean(Class.forName("io.dataease.datasource.manage.DataSourceManage", true, loader));
                Object demo = call(manager, "getCoreDatasource", id);
                if (demo == null || !"mysql".equals(call(demo, "getType")) || !"Demo".equals(call(demo, "getName"))) return;
                Object engine = call(manager, "getCoreDatasource", -1L);
                if (!"mysql".equals(call(engine, "getType"))) return;
                String config = Objects.toString(call(demo, "getConfiguration"), "");
                if (!sharedDemo(json.readTree(config), json.readTree(Objects.toString(call(engine, "getConfiguration"), ""))))
                    return;
                Class<?> schemaType = Class.forName("io.dataease.extensions.datasource.dto.DatasourceSchemaDTO", true, loader);
                Object schema = schemaType.getConstructor().newInstance();
                call(schema, "setId", id);
                call(schema, "setSchemaAlias", alias);
                call(schema, "setType", "mysql");
                call(schema, "setConfiguration", config);
                synchronized (enginePoolLock) {
                    if (missingPool(provider, alias)) call(provider, "update", schema);
                    demoPool = missingPool(provider, alias) ? "unavailable" : "registered";
                }
            } catch (Exception ignored) {
                // Demo is optional. Never log reflective errors or serialized connection data.
                demoPool = "unavailable";
            }
        }

        Map<String, Object> verifyExcelTables(Object requested, Object requestedRoute, boolean repairMissingPool)
                throws Exception {
            if (!(requested instanceof List<?> tables) || tables.isEmpty() || tables.size() > 32)
                throw new IllegalArgumentException("工作表清单无效");
            ClassLoader loader = context.getClassLoader();
            // The public datasource lookup resolves the engine configuration in both V2 and V3.
            // The lower-level engine repository can return an encrypted value on V3.
            Object manager = context.getBean(Class.forName("io.dataease.datasource.manage.DataSourceManage", true, loader));
            Object engine = call(manager, "getCoreDatasource", -1L);
            if (!"mysql".equals(call(engine, "getType"))) throw new IllegalStateException("引擎类型不受支持");
            String configuration = Objects.toString(call(engine, "getConfiguration"), "");
            var engineConfig = json.readTree(configuration);
            if (!(requestedRoute instanceof Map<?, ?> route) || engineConfig == null || !engineConfig.isObject()
                    || engineConfig.path("useSSH").asBoolean()
                    || !engineConfig.path("host").asText().equalsIgnoreCase(Objects.toString(route.get("host"), ""))
                    || !Objects.equals(engineConfig.path("port").asInt(3306), route.get("port"))
                    || !Objects.equals(engineConfig.path("dataBase").asText(), route.get("database"))
                    || !Set.of("", "hostname").contains(engineConfig.path("urlType").asText("").toLowerCase(Locale.ROOT)))
                throw new IllegalStateException("运行中的引擎配置已变化");
            Class<?> schemaType = Class.forName("io.dataease.extensions.datasource.dto.DatasourceSchemaDTO", true, loader);
            Object schema = schemaType.getConstructor().newInstance();
            Object id = call(engine, "getId");
            call(schema, "setId", id);
            call(schema, "setType", "mysql");
            call(schema, "setConfiguration", configuration);
            String alias = "s_a_" + id;
            call(schema, "setSchemaAlias", alias);
            Class<?> requestType = Class.forName("io.dataease.extensions.datasource.dto.DatasourceRequest", true, loader);
            Object provider = context.getBean("calciteProvider");
            if (repairMissingPool) {
                synchronized (enginePoolLock) {
                    // Use the same pool initialization method as DataEase's engine settings.
                    if (missingPool(provider, alias)) call(provider, "update", schema);
                }
            }
            List<Boolean> nonempty = new ArrayList<>();
            for (Object table : tables) {
                if (!(table instanceof String name) || name.isBlank() || name.length() > 64
                        || name.chars().anyMatch(Character::isISOControl))
                    throw new IllegalArgumentException("工作表名称无效");
                Object query = requestType.getConstructor().newInstance();
                call(query, "setDsList", Map.of(id, schema));
                call(query, "setIsCross", false);
                call(query, "setQuery", "SELECT 1 AS deops_row FROM `" + name.replace("`", "``") + "` LIMIT 1");
                Object result = call(provider, "fetchResultField", query);
                if (!(result instanceof Map<?, ?> rows) || !(rows.get("data") instanceof List<?> values))
                    throw new IllegalStateException("无法读取引擎查询结果");
                nonempty.add(!values.isEmpty());
            }
            return Map.of("nonempty", nonempty);
        }
        String digest(Object value) throws Exception {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)));
        }
        String key(Object key) throws Exception { return call(key, "getGroup") + "/" + call(key, "getName"); }
        String category(Object detail) throws Exception {
            String type = ((Class<?>) call(detail, "getJobClass")).getName();
            String group = String.valueOf(call(call(detail, "getKey"), "getGroup"));
            if (type.equals("io.dataease.job.schedule.ExtractDataJob")) return "sync";
            if (type.equals("io.dataease.job.schedule.DeXpackDataSyncTaskScheduleJob")
                    && Set.of("SYNC_TASK", "SYNC_SIMPLE_TASK").contains(group)) return "sync";
            if (type.equals("io.dataease.job.schedule.DeXpackScheduleJob")) {
                if (group.equals("REPORT_TASK")) return "reports";
                if (group.equals("THRESHOLD_TASK")) return "alerts";
            }
            return "unsupported";
        }
        boolean licensed(Object detail) {
            try {
                if (((Class<?>) call(detail, "getJobClass")).getName().equals("io.dataease.job.schedule.ExtractDataJob")) return true;
                Class<?> license = Class.forName("io.dataease.license.utils.LicenseUtil", false, context.getClassLoader());
                // Validation populates the native license state for the calling Quartz/HTTP thread.
                if (!Boolean.TRUE.equals(license.getMethod("validate").invoke(null))
                        || !Boolean.TRUE.equals(license.getMethod("licenseValid").invoke(null))) return false;
                String group = String.valueOf(call(call(detail, "getKey"), "getGroup"));
                String bean = Set.of("SYNC_TASK", "SYNC_SIMPLE_TASK").contains(group)
                        ? "dataSyncTaskExecutorInteractImpl" : "xpackTaskExecutorInteractImpl";
                Class<?> factory = Class.forName("io.dataease.utils.CommonBeanFactory", false, context.getClassLoader());
                return factory.getMethod("getBean", String.class).invoke(null, bean) != null;
            } catch (Exception unavailable) { return false; }
        }
        List<Object> keys(Object scheduler) throws Exception {
            Class<?> matcher = Class.forName("org.quartz.impl.matchers.GroupMatcher", false, context.getClassLoader());
            return new ArrayList<>((Set<?>) call(scheduler, "getJobKeys", matcher.getMethod("anyJobGroup").invoke(null)));
        }
        List<Object> triggers(Object scheduler, Object key) throws Exception {
            return new ArrayList<>((List<?>) call(scheduler, "getTriggersOfJob", key));
        }
        String definition(Object scheduler, Object key) throws Exception {
            Object detail = call(scheduler, "getJobDetail", key);
            // Vendor annotation jobs can carry Spring beans/method invokers in their data map.
            // They are never eligible; do not serialize their object graph or configuration.
            if (category(detail).equals("unsupported"))
                return digest(List.of(key(key), ((Class<?>) call(detail, "getJobClass")).getName()));
            List<Object> plans = new ArrayList<>();
            for (Object trigger : triggers(scheduler, key)) {
                Map<String, Object> plan = new TreeMap<>();
                plan.put("key", key(call(trigger, "getKey")));
                for (String field : List.of("StartTime", "EndTime", "MisfireInstruction", "CronExpression", "TimeZone", "RepeatInterval", "RepeatCount")) {
                    try { plan.put(field, String.valueOf(call(trigger, "get" + field))); }
                    catch (NoSuchMethodException ignored) { }
                }
                plan.put("data", call(trigger, "getJobDataMap"));
                plans.add(plan);
            }
            plans.sort(Comparator.comparing(Object::toString));
            return digest(List.of(key(key), ((Class<?>) call(detail, "getJobClass")).getName(), call(detail, "getJobDataMap"), plans));
        }
        String grant(String name, Object scheduler, Object key) throws Exception {
            return digest(List.of(name, key(key), definition(scheduler, key)));
        }
        synchronized Map<String, Object> inventory() throws Exception {
            if (context.getBean(ApplicationAvailability.class).getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC)
                throw new IllegalStateException("应用尚未就绪");
            if (schedulers.isEmpty()) throw new IllegalStateException("未发现调度器");
            if (schedulers.size() != 1) throw new IllegalStateException("存在多个调度器");
            Class<?> repo = Class.forName("org.quartz.impl.SchedulerRepository", false, context.getClassLoader());
            Collection<?> actual = (Collection<?>) repo.getMethod("lookupAll").invoke(repo.getMethod("getInstance").invoke(null));
            // Spring may intentionally unbind its SchedulerFactoryBean scheduler from this
            // repository (exposeSchedulerInRepository=false). Extra repository schedulers fail.
            if (!schedulers.values().containsAll(actual))
                throw new IllegalStateException("存在未受管调度器");
            List<Map<String, Object>> jobs = new ArrayList<>();
            boolean schedulingSuspended = true;
            int runningJobs = 0;
            for (var entry : schedulers.entrySet()) {
                Object scheduler = entry.getValue();
                if (Boolean.TRUE.equals(call(scheduler, "isShutdown"))
                        || call(call(scheduler, "getListenerManager"), "getTriggerListener", LISTENER) == null)
                    throw new IllegalStateException("调度保护未生效");
                schedulingSuspended &= Boolean.TRUE.equals(call(scheduler, "isInStandbyMode"));
                runningJobs += ((List<?>) call(scheduler, "getCurrentlyExecutingJobs")).size();
                for (Object key : keys(scheduler)) {
                    if (jobs.size() >= 1000) throw new IllegalStateException("任务超过1000项，请先在DataEase缩小任务范围");
                    Object detail = call(scheduler, "getJobDetail", key);
                    List<Object> triggers = triggers(scheduler, key);
                    String category = category(detail), id = digest(List.of(entry.getKey(), key(key)));
                    boolean available = !category.equals("unsupported") && !triggers.isEmpty() && licensed(detail);
                    String reason = available ? "" : category.equals("unsupported") ? "此类任务暂不支持恢复" : triggers.isEmpty() ? "没有可运行的计划" : "企业插件或有效授权未就绪";
                    Date next = null;
                    for (Object trigger : triggers) {
                        try { call(trigger, "getCronExpression"); }
                        catch (NoSuchMethodException notCron) {
                            if (!Integer.valueOf(-1).equals(call(trigger, "getRepeatCount"))) {
                                available = false; reason = "一次性或有限次数计划暂不支持恢复，请先在DataEase处理";
                            }
                        }
                        String state = String.valueOf(call(scheduler, "getTriggerState", call(trigger, "getKey")));
                        if (!Set.of("NORMAL", "BLOCKED").contains(state) && !(state.equals("PAUSED") && guardPaused.contains(id))) {
                            available = false; reason = "业务任务已暂停、计划已结束或触发器异常，请先在DataEase处理";
                        }
                        Date date = (Date) call(trigger, "getFireTimeAfter", new Date());
                        if (date == null) { available = false; reason = "计划已结束"; }
                        else if (next == null || date.before(next)) next = date;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", id); row.put("taskId", String.valueOf(call(key, "getName")));
                    row.put("group", String.valueOf(call(key, "getGroup"))); row.put("category", category);
                    row.put("definition", definition(scheduler, key)); row.put("available", available);
                    row.put("reason", reason); row.put("enabled", available && !Boolean.TRUE.equals(call(scheduler, "isInStandbyMode")) && allowed.contains(grant(entry.getKey(), scheduler, key)));
                    row.put("preservesSchedule", true);
                    row.put("nextRunAt", next == null ? "" : next.toInstant().toString());
                    jobs.add(row);
                }
            }
            jobs.sort(Comparator.comparing(row -> String.valueOf(row.get("id"))));
            return Map.of("guardVersion", 2, "epoch", epoch, "adminCacheInvalidation", true, "demoPool", demoPool,
                    "schedulersPaused", schedulingSuspended && runningJobs == 0,
                    "schedulingSuspended", schedulingSuspended, "runningJobs", runningJobs,
                    "grantId", grantId, "snapshot", digest(List.of(epoch, grantId, jobs.stream().map(row -> List.of(row.get("id"), row.get("definition"), row.get("available"), row.get("enabled"))).toList())), "jobs", jobs);
        }
        // A restored database can have an unknown admin password. Invalidate only
        // the built-in local administrator, using the same cache as DataEase.
        void invalidateAdminCache() throws ReflectiveOperationException {
            ClassLoader loader = context.getClassLoader();
            Class<?> keys = Class.forName("io.dataease.constant.CacheConstant$UserCacheConstant", false, loader);
            String name;
            try {
                name = (String) keys.getField("BASE_USER_CACHE").get(null);
            } catch (NoSuchFieldException v2) {
                name = (String) keys.getField("LOGIN_USER_CACHE").get(null);
            }
            Class.forName("io.dataease.utils.CacheUtils", false, loader)
                    .getMethod("keyRemove", String.class, String.class).invoke(null, name, "1");
        }

        synchronized Map<String, Object> apply(Map<String, Object> input) throws Exception {
            if (Boolean.TRUE.equals(input.get("revoke"))) {
                if (!(input.get("selected") instanceof List<?> selected) || !selected.isEmpty())
                    throw new IllegalArgumentException("撤销只能暂停全部后续调度");
                if (grantId.isBlank() || !grantId.equals(input.get("grantId")) || !epoch.equals(input.get("epoch")))
                    throw new IllegalArgumentException("授权已变化，请刷新实际状态");
                grantId = "";
                allowed = Set.of();
                for (Object scheduler : schedulers.values()) call(scheduler, "standby");
                return inventory();
            }
            Map<String, Object> before = inventory();
            if (!Objects.equals(before.get("snapshot"), input.get("snapshot"))) throw new IllegalArgumentException("任务或运行状态已变化，请刷新后重新确认");
            if (!(input.get("selected") instanceof List<?> selected) || selected.size() > 1000
                    || selected.stream().anyMatch(value -> !(value instanceof String))) throw new IllegalArgumentException("请选择明确的任务");
            Set<?> ids = new HashSet<>(selected);
            var rows = (List<Map<String, Object>>) before.get("jobs");
            if (rows.stream().filter(row -> ids.contains(row.get("id")) && Boolean.TRUE.equals(row.get("available"))).count() != ids.size())
                throw new IllegalArgumentException("所选任务不存在、已停用或尚不支持恢复");
            if (!ids.isEmpty()) {
                // Inventory can take time. Check again before clearing the current grant.
                for (Object scheduler : schedulers.values())
                    if (!((List<?>) call(scheduler, "getCurrentlyExecutingJobs")).isEmpty())
                        throw new IllegalArgumentException("自动任务正在执行，未更改调度。请等任务结束后刷新重试。");
            }
            // A trigger can fire between the last read and standby. Nothing has been
            // rescheduled yet, so on conflict resume only previously active schedulers.
            Set<String> previous = allowed;
            if (!ids.isEmpty()) {
                var active = new ArrayList<>();
                try {
                    for (Object scheduler : schedulers.values()) {
                        if (!Boolean.TRUE.equals(call(scheduler, "isInStandbyMode"))) {
                            active.add(scheduler);
                            call(scheduler, "standby");
                        }
                    }
                    for (Object scheduler : schedulers.values())
                        if (!((List<?>) call(scheduler, "getCurrentlyExecutingJobs")).isEmpty())
                            throw new IllegalArgumentException("自动任务刚开始执行，请等任务结束后刷新重试。");
                } catch (Exception conflict) {
                    for (Object scheduler : active) call(scheduler, "start");
                    throw conflict;
                }
            }
            grantId = "";
            allowed = Set.of();
            try {
                if (ids.isEmpty()) {
                    for (Object scheduler : schedulers.values()) call(scheduler, "standby");
                    return inventory();
                }
                Set<String> grants = new HashSet<>();
                for (var entry : schedulers.entrySet()) {
                    Object scheduler = entry.getValue();
                    for (Object key : keys(scheduler)) {
                        String id = digest(List.of(entry.getKey(), key(key)));
                        if (!ids.contains(id)) {
                            if (triggers(scheduler, key).stream().allMatch(trigger -> {
                                try { return !"PAUSED".equals(String.valueOf(call(scheduler, "getTriggerState", call(trigger, "getKey")))); }
                                catch (Exception error) { return false; }
                            })) guardPaused.add(id);
                            call(scheduler, "pauseJob", key);
                            continue;
                        }
                        String current = grant(entry.getKey(), scheduler, key);
                        if (previous.contains(current)) {
                            grants.add(current);
                            continue;
                        }
                        // A SimpleTrigger fires at its start time. Keep its original phase,
                        // including distinct offsets for multiple triggers of the same job.
                        for (Object trigger : triggers(scheduler, key)) {
                            Date start = (Date) call(trigger, "getFireTimeAfter", new Date());
                            if (start == null) throw new IllegalStateException("计划已结束，请刷新任务清单。");
                            Object builder = call(trigger, "getTriggerBuilder");
                            call(builder, "startAt", start);
                            if (call(scheduler, "rescheduleJob", call(trigger, "getKey"), call(builder, "build")) == null)
                                throw new IllegalStateException("任务计划已变化，请刷新后重新确认。");
                        }
                        call(scheduler, "resumeJob", key);
                        guardPaused.remove(id);
                        grants.add(grant(entry.getKey(), scheduler, key));
                    }
                }
                grantId = Objects.toString(input.get("grantId"), "");
                allowed = Set.copyOf(grants);
                for (Object scheduler : schedulers.values()) call(scheduler, "start");
                return inventory();
            } catch (Exception failure) {
                grantId = "";
                allowed = Set.of();
                for (Object scheduler : schedulers.values()) call(scheduler, "standby");
                throw failure;
            }
        }
    }

    public static final class StatusServlet extends HttpServlet {
        private final GuardState state;
        StatusServlet(GuardState state) { this.state = state; }
        private boolean local(HttpServletRequest request) {
            return List.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1").contains(request.getRemoteAddr());
        }
        @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
            if (!local(request)) { response.sendError(404); return; }
            try { respond(response, 200, state.inventory()); }
            catch (Exception unavailable) {
                respond(response, 503, Map.of("guardVersion", 2, "schedulersPaused", false,
                        "reason", unavailable instanceof IllegalStateException ? unavailable.getMessage()
                                : "调度状态无法完整核验（" + unavailable.getClass().getSimpleName() + "）"));
            }
        }
        @Override protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
            if (!local(request) || !MessageDigest.isEqual(state.token.getBytes(StandardCharsets.UTF_8),
                    Objects.toString(request.getHeader("X-DEOPS-Guard"), "").getBytes(StandardCharsets.UTF_8))) {
                response.sendError(404); return;
            }
            try {
                byte[] bytes = request.getInputStream().readNBytes(128 * 1024 + 1);
                if (bytes.length > 128 * 1024) throw new IllegalArgumentException("任务清单超过限制");
                @SuppressWarnings("unchecked")
                Map<String, Object> command = state.json.readValue(bytes, Map.class);
                if (command.equals(Map.of("operation", "invalidateAdminCache"))) {
                    try {
                        state.invalidateAdminCache();
                        respond(response, 200, Map.of("invalidated", true));
                    } catch (ReflectiveOperationException | LinkageError unavailable) {
                        respond(response, 409, Map.of("invalidated", false));
                    }
                    return;
                }
                if ("verifyExcel".equals(command.get("operation"))) {
                    try { respond(response, 200, state.verifyExcelTables(command.get("tables"), command.get("route"),
                            Boolean.TRUE.equals(command.get("repairMissingPool")))); }
                    catch (Exception unavailable) { respond(response, 409, Map.of("message", "DataEase 无法查询 Excel 引擎表")); }
                    return;
                }
                respond(response, 200, state.apply(command));
            } catch (Exception failure) {
                // Reflective exceptions can contain vendor configuration or task payloads.
                String message = failure instanceof IllegalArgumentException || failure instanceof IllegalStateException
                        ? failure.getMessage() : "恢复未完成，调度器已保持暂停，请刷新状态后重新检查";
                respond(response, 409, Map.of("message", message));
            }
        }
        private void respond(HttpServletResponse response, int status, Map<String, Object> body) throws IOException {
            response.setStatus(status); response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8"); state.json.writeValue(response.getWriter(), body);
        }
    }
}
