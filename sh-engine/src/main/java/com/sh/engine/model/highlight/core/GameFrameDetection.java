package com.sh.engine.model.highlight.core;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sh.engine.constant.HighlightGame;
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
    private Boolean spectating;

    /** 只由请求端选择固定响应类型；错误路由、缺少必需字段与空检测结果严格区分。 */
    public static GameFrameDetection parse(HighlightGame game, String body) {
        JSONObject object = JSON.parseObject(body);
        if (game == null || object == null || !game.name().equals(object.getString("game"))
                || !object.containsKey("health") || !object.containsKey("spectating")) {
            throw new IllegalArgumentException("Unexpected game frame response");
        }
        GameFrameDetection result;
        switch (game) {
            case LOL:
                if (!object.containsKey("kills") || !object.containsKey("deaths") || !object.containsKey("assists")) {
                    throw new IllegalArgumentException("Missing LOL KDA fields");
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
