package com.sh.engine.model.highlight.core;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.annotation.JSONField;
import com.alibaba.fastjson.parser.Feature;
import com.sh.engine.constant.HighlightGame;
import com.sh.engine.model.highlight.lol.LOLHeroPositionEnum;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/** stream-detect 单帧响应。未知读数保留 null，不跨请求推断身份或累积战绩。 */
@Getter
@Setter
public abstract class GameFrameDetection implements Serializable {
    private static final long serialVersionUID = 1L;
    private HighlightGame game;
    private int width;
    private int height;
    private Integer health;
    // Redisson 的 Java 序列化按声明类匹配字段。保留旧存储位置，仅由需要观战的游戏公开读写。
    @Getter(AccessLevel.NONE) @Setter(AccessLevel.NONE)
    private Boolean spectating;

    /** 只由请求端选择固定响应类型；错误路由、缺少必需字段与空检测结果严格区分。 */
    public static GameFrameDetection parse(HighlightGame game, String body) {
        JSONObject object = JSON.parseObject(body);
        if (game == HighlightGame.LOL && object != null && object.containsKey("metadata")) {
            object = LolFrameDetection.readSections(object);
        }
        if (game == null || object == null || !game.name().equals(object.getString("game"))
                || !object.containsKey("health") || (game != HighlightGame.LOL && !object.containsKey("spectating"))) {
            throw new IllegalArgumentException("Unexpected game frame response");
        }
        GameFrameDetection result;
        switch (game) {
            case LOL:
                if (!object.containsKey("kills") || !object.containsKey("deaths") || !object.containsKey("assists")) {
                    throw new IllegalArgumentException("Missing LOL KDA fields");
                }
                if (!HealthBars.valid(object.get("healthBars"), object.getIntValue("width"), object.getIntValue("height"))) {
                    throw new IllegalArgumentException("Invalid LOL health bars");
                }
                result = object.toJavaObject(LolFrameDetection.class);
                break;
            case VALORANT:
                result = object.toJavaObject(ValorantFrameDetection.class);
                break;
            case DELTA:
                result = object.toJavaObject(DeltaFrameDetection.class);
                break;
            default: throw new IllegalArgumentException("Unknown frame type");
        }
        if (result.width <= 0 || result.height <= 0 || !result.valid()) {
            throw new IllegalArgumentException("Invalid " + game + " frame observations");
        }
        return result;
    }

    protected abstract boolean valid();

    /** 生命值和上限必须同时出现，残血和零血不能被当成缺失值。 */
    protected boolean validHealth(Integer maximum) {
        return health == null ? maximum == null : maximum != null && maximum > 0 && health >= 0 && health <= maximum;
    }

    @Getter @Setter
    public static final class LolFrameDetection extends GameFrameDetection {
        private static final long serialVersionUID = 1L;
        private Integer kills;
        private Integer deaths;
        private Integer assists;
        private Integer maxHealth;
        private Integer combo;
        private Integer gameTime;
        private Boolean dead;
        private Integer respawnSeconds;
        private List<List<Integer>> killFeed;
        // 未开启、旧版响应或旧缓存为 null，已开启但没有可见英雄时保留空分组。
        // 血条各层只绑定原始校验所用的精确键，避免相似字段绕过校验。
        @JSONField(parseFeatures = Feature.DisableFieldSmartMatch)
        private HealthBars healthBars;

        /** 分组响应只提取剪辑需要的字段。旧服务的平铺响应仍走原解析路径。 */
        private static JSONObject readSections(JSONObject source) {
            if (!(source.get("metadata") instanceof JSONObject) || !source.containsKey("detectHud")
                    || !source.containsKey("detectKillFeed")) {
                throw new IllegalArgumentException("Missing LOL detection sections");
            }
            JSONObject metadata = source.getJSONObject("metadata");
            Object hud = source.get("detectHud");
            if (hud != null && !(hud instanceof JSONObject)) {
                throw new IllegalArgumentException("Invalid LOL HUD");
            }
            JSONObject result = hud == null ? new JSONObject() : (JSONObject) hud;
            if (hud == null) {
                for (String key : new String[]{"health", "kills", "deaths", "assists"}) {
                    result.put(key, null);
                }
            }
            result.put("game", metadata.get("game"));
            result.put("width", metadata.get("width"));
            result.put("height", metadata.get("height"));
            result.put("killFeed", readFeed(source.get("detectKillFeed")));
            result.put("healthBars", source.get("detectHealthBars"));
            return result;
        }

        /** 每个头像只取角色名称，映射到既有规则使用的内部标签；不依赖头像排序。 */
        private static List<List<Integer>> readFeed(Object feed) {
            if (feed == null) { return Collections.emptyList(); }
            if (!(feed instanceof JSONArray)) { throw new IllegalArgumentException("Invalid LOL kill feed"); }
            List<List<Integer>> rows = new ArrayList<>();
            for (Object row : (JSONArray) feed) {
                if (!(row instanceof JSONArray)) { throw new IllegalArgumentException("Invalid LOL kill feed row"); }
                List<Integer> labels = new ArrayList<>();
                for (Object icon : (JSONArray) row) {
                    labels.add(readRole(icon));
                }
                rows.add(labels);
            }
            return rows;
        }

        /** 未知角色不能当成没有击杀。 */
        private static int readRole(Object icon) {
            if (icon instanceof JSONObject) {
                Object label = ((JSONObject) icon).get("label");
                for (LOLHeroPositionEnum role : LOLHeroPositionEnum.values()) {
                    if (role.getName().equals(label)) { return role.getLabelId(); }
                }
            }
            throw new IllegalArgumentException("Invalid LOL kill feed role");
        }

        public void setKillFeed(List<List<Integer>> rows) {
            killFeed = rows == null ? null : rows.stream()
                    .map(row -> row == null ? null : Collections.unmodifiableList(new ArrayList<>(row)))
                    .collect(Collectors.collectingAndThen(Collectors.toList(), Collections::unmodifiableList));
        }

        @Override
        protected boolean valid() {
            boolean missing = kills == null && deaths == null && assists == null;
            boolean complete = kills != null && kills >= 0 && deaths != null && deaths >= 0 && assists != null && assists >= 0;
            return (missing || complete) && validHealth(maxHealth) && killFeed != null
                    && killFeed.stream().allMatch(row -> row != null && !row.contains(null))
                    && (gameTime == null || gameTime >= 0)
                    && (combo == null || combo >= 2 && combo <= 5)
                    && (respawnSeconds == null || respawnSeconds >= 0 && Boolean.TRUE.equals(dead));
        }
    }

    /** 同一帧内按阵营分组，列表顺序不代表跨帧身份。 */
    @Getter @Setter
    public static final class HealthBars implements Serializable {
        private static final long serialVersionUID = 1L;
        @JSONField(parseFeatures = Feature.DisableFieldSmartMatch)
        private HealthBar self;
        @JSONField(parseFeatures = Feature.DisableFieldSmartMatch)
        private List<HealthBar> allies;
        @JSONField(parseFeatures = Feature.DisableFieldSmartMatch)
        private List<HealthBar> enemies;

        public void setAllies(List<HealthBar> bars) {
            allies = bars == null ? null : Collections.unmodifiableList(new ArrayList<>(bars));
        }

        public void setEnemies(List<HealthBar> bars) {
            enemies = bars == null ? null : Collections.unmodifiableList(new ArrayList<>(bars));
        }

        /** 旧帧允许缺少分组，已运行的两组列表即使没有目标也必须存在。 */
        private static boolean valid(Object value, int width, int height) {
            if (value == null) { return true; }
            if (!(value instanceof JSONObject)) { return false; }
            JSONObject bars = (JSONObject) value;
            Object self = bars.get("self");
            if (self != null && !HealthBar.valid(self, width, height)) { return false; }
            for (String team : new String[]{"allies", "enemies"}) {
                Object list = bars.get(team);
                if (!(list instanceof JSONArray)) { return false; }
                for (Object bar : (JSONArray) list) {
                    if (!HealthBar.valid(bar, width, height)) { return false; }
                }
            }
            return true;
        }
    }

    /** 原图中血条有效区域左端的中心点。护盾或遮挡导致比例未知时只保留位置。 */
    @Getter @Setter
    public static final class HealthBar implements Serializable {
        private static final long serialVersionUID = 1L;
        @JSONField(parseFeatures = Feature.DisableFieldSmartMatch)
        private Integer x;
        @JSONField(parseFeatures = Feature.DisableFieldSmartMatch)
        private Integer y;
        @JSONField(parseFeatures = Feature.DisableFieldSmartMatch)
        private Double healthRatio;

        /** 在反序列化前校验原始类型，避免小数坐标被截断或布尔值被转为血量。 */
        private static boolean valid(Object value, int width, int height) {
            if (!(value instanceof JSONObject)) { return false; }
            JSONObject bar = (JSONObject) value;
            Object x = bar.get("x");
            Object y = bar.get("y");
            Object ratio = bar.get("healthRatio");
            return x instanceof Integer && (int) x >= 0 && (int) x < width
                    && y instanceof Integer && (int) y >= 0 && (int) y < height
                    && (ratio == null || ratio instanceof Number && ((Number) ratio).doubleValue() >= 0
                    && ((Number) ratio).doubleValue() <= 1);
        }
    }

    @Getter @Setter
    public static final class ValorantFrameDetection extends GameFrameDetection {
        private static final long serialVersionUID = 1L;
        private Integer ourScore;
        private Integer enemyScore;
        private Integer ourAlive;
        private Integer enemyAlive;
        private Double secondsLeft;
        private Boolean spikePlanted;
        private Boolean defusing;
        private Double defuseProgress;
        private String defuseActor;
        private String roundResult;
        private Boolean ace;
        private Boolean selfAce;
        private List<FeedRow> killFeed;
        private Long reviveHash;
        private Integer repeatKills;

        public Boolean getSpectating() { return super.spectating; }
        public void setSpectating(Boolean value) { super.spectating = value; }

        public void setKillFeed(List<FeedRow> rows) {
            killFeed = rows == null ? null : Collections.unmodifiableList(new ArrayList<>(rows));
        }

        @Override
        protected boolean valid() {
            return (getHealth() == null || getHealth() >= 0 && getHealth() <= 100)
                    && (repeatKills == null || reviveHash != null && repeatKills >= 2 && repeatKills <= 4)
                    && (ourScore == null || ourScore >= 0) && (enemyScore == null || enemyScore >= 0)
                    && (ourAlive == null || ourAlive >= 0 && ourAlive <= 5)
                    && (enemyAlive == null || enemyAlive >= 0 && enemyAlive <= 5)
                    && (secondsLeft == null || Double.isFinite(secondsLeft) && secondsLeft >= 0)
                    && (!Boolean.TRUE.equals(selfAce) || Boolean.TRUE.equals(ace))
                    && (defuseProgress == null || defuseProgress >= 0 && defuseProgress <= 1)
                    && killFeed != null && killFeed.stream().allMatch(row -> row != null && row.valid());
        }
    }

    @Getter @Setter
    public static final class FeedRow implements Serializable {
        private static final long serialVersionUID = 1L;
        private String killer;
        private String victim;
        private Float confidence;
        private Long rowHash;

        /** 只接受恰好一侧已识别为本人的完整战报。 */
        private boolean valid() {
            return killer != null && !killer.trim().isEmpty() && victim != null && !victim.trim().isEmpty()
                    && ("我".equals(killer) != "我".equals(victim)) && rowHash != null
                    && confidence != null && confidence >= 0 && confidence <= 1;
        }
    }

    @Getter @Setter
    public static final class DeltaFrameDetection extends GameFrameDetection {
        private static final long serialVersionUID = 1L;
        private Integer maxHealth;
        private String playerName;
        private boolean operatorHud;
        private Boolean downed;
        private Boolean evacuating;
        private String result;
        private String eliminationReason;
        private List<Notice> events;

        public Boolean getSpectating() { return super.spectating; }
        public void setSpectating(Boolean value) { super.spectating = value; }

        public void setEvents(List<Notice> rows) {
            events = rows == null ? null : Collections.unmodifiableList(new ArrayList<>(rows));
        }

        @Override
        protected boolean valid() {
            return validHealth(maxHealth) && (eliminationReason == null || !Boolean.TRUE.equals(getSpectating())
                    && ("棋差一着".equals(result) || "撤离失败".equals(result))
                    && eliminationReason.matches("[一-龥]{2,12}")) && events != null && events.stream().allMatch(row -> row != null
                    && row.target != null && !row.target.trim().isEmpty() && row.text != null
                    && ("defeat".equals(row.type) || "knockdown".equals(row.type) || "assist".equals(row.type)));
        }
    }

    @Getter @Setter
    public static final class Notice implements Serializable {
        private static final long serialVersionUID = 1L;
        private String type;
        private String actor;
        private String target;
        private String text;
    }
}
