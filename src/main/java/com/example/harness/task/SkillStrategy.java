package com.example.harness.task;

/**
 * 定义 Task 级 Skill 提供策略。生产自然语言入口使用 PRELOADED；
 * NO_SKILL 仅供调用方已明确执行口径的结构化简单任务使用。
 */
public enum SkillStrategy {
    NO_SKILL,
    PROGRESSIVE_DISCLOSURE,
    PRELOADED;

    public static final String DEFAULT_PRELOADED_SKILL = "database-exploration";
}
