package com.deepseek.demo.service;

import com.deepseek.demo.annotation.ActionType;
import com.deepseek.demo.annotation.ToolDomain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityGuardTest {

    private CapabilityGuard guard;
    private ToolMeta taskQueryTool;

    @BeforeEach
    void setUp() throws NoSuchMethodException {
        guard = new CapabilityGuard();
        taskQueryTool = new ToolMeta(
                "jira_query_task", "查询 Jira 任务",
                List.of(), List.of(), ActionType.READ,
                ToolDomain.TASK_MANAGEMENT,
                List.of("task:read", "task:search"),
                null, Object.class.getMethod("toString")
        );
    }

    @Test
    void shouldPassWhenCapabilityMatches() {
        CapabilityGuard.Result result = guard.validate(
                "帮我查一下张三的工单",
                taskQueryTool);

        assertTrue(result.isPassed());
    }

    @Test
    void shouldRejectWhenCapabilityMismatches() throws NoSuchMethodException {
        ToolMeta deployTool = new ToolMeta(
                "jenkins_deploy", "部署到测试环境",
                List.of(), List.of(), ActionType.WRITE,
                ToolDomain.CI_CD,
                List.of("deploy:execute"),
                null, Object.class.getMethod("toString")
        );

        CapabilityGuard.Result result = guard.validate(
                "帮我查一下张三的工单",
                deployTool);

        assertFalse(result.isPassed());
        assertNotNull(result.getReason());
    }

    @Test
    void shouldMatchRealDelegationCapability() throws NoSuchMethodException {
        java.lang.reflect.Method method = com.deepseek.demo.service.tools.MultiAgentTools.class
                .getMethod("delegateTask", String.class, String.class);
        com.deepseek.demo.annotation.Tool annotation = method.getAnnotation(com.deepseek.demo.annotation.Tool.class);
        ToolMeta delegate = new ToolMeta(annotation.name(), annotation.description(), List.of(), List.of(),
                annotation.action(), annotation.domain(), List.of(annotation.capabilities()), null, method);

        assertTrue(guard.validate("请把复杂子任务委派给专家处理", delegate).isPassed());
        assertFalse(guard.validate("查询库存", delegate).isPassed());
    }

    @Test
    void shouldPassWhenNoCapabilitiesDeclared() throws NoSuchMethodException {
        ToolMeta noCapTool = new ToolMeta(
                "simple_tool", "简单工具",
                List.of(), List.of(), ActionType.READ,
                ToolDomain.SEARCH,
                List.of(),
                null, Object.class.getMethod("toString")
        );

        CapabilityGuard.Result result = guard.validate("随便查查", noCapTool);
        assertTrue(result.isPassed());
    }
}
