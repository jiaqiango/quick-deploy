package com.example.quickdeploy.config;

import com.example.quickdeploy.controller.ConsoleHandoverController;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConsoleHandoverTest {

    @RestController
    static class DummyApiController {
        @GetMapping("/api/ping")
        public String ping() {
            return "pong";
        }
    }

    @Test
    void handoverStateMachineTransitionsAndShutdownWakeup() throws Exception {
        ConsoleProperties noSecret = new ConsoleProperties();
        ConsoleHandover activeByDefault = new ConsoleHandover(noSecret);
        assertTrue(activeByDefault.beginScheduled());
        activeByDefault.finishScheduled();
        assertTrue(activeByDefault.enterApiRequest());
        activeByDefault.endRequest();

        ConsoleProperties withSecret = new ConsoleProperties();
        withSecret.setHandoverSecret("s3cr3t");
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(ConsoleProperties.class, () -> withSecret);
            ctx.register(ConsoleHandover.class);
            ctx.refresh();
            ConsoleHandover warming = ctx.getBean(ConsoleHandover.class);
            assertFalse(warming.isReady());
            warming.ready();
            assertTrue(warming.isReady());
            assertFalse(warming.beginScheduled());
            assertTrue(warming.idle());

            // ContextClosedEvent aborts a warming console so waiting requests unblock.
            AtomicBoolean entered = new AtomicBoolean(true);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch finished = new CountDownLatch(1);
            Thread waiter = new Thread(() -> {
                try {
                    started.countDown();
                    entered.set(warming.enterApiRequest());
                } catch (InterruptedException ignored) {
                } finally {
                    finished.countDown();
                }
            });
            waiter.start();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            Thread.sleep(50);
            ctx.close();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertFalse(entered.get());
            assertFalse(warming.isReady());
            assertFalse(warming.activate());
        }
    }

    @Test
    void controllerEnforcesSecretLoopbackDirectnessAndFilterOrder() throws Exception {
        ConsoleProperties props = new ConsoleProperties();
        props.setHandoverSecret("handover-secret");
        props.setApiToken("api-secret");
        ConsoleHandover handover = new ConsoleHandover(props);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ConsoleHandoverController(handover, props), new DummyApiController())
                .addFilters(new ApiTokenFilter(props), new ConsoleHandoverFilter(handover))
                .build();

        // Filter ordering: ApiTokenFilter precedes ConsoleHandoverFilter.
        assertTrue(ApiTokenFilter.class.getAnnotation(Order.class).value()
                < ConsoleHandoverFilter.class.getAnnotation(Order.class).value());

        // Unauthenticated /api/* fails immediately with 401 even while WARMING.
        mvc.perform(get("/api/ping")).andExpect(status().isUnauthorized());

        // Ready endpoint checks loopback, direct connection, and ApplicationReadyEvent.
        mvc.perform(get("/internal/self-update/ready")).andExpect(status().isServiceUnavailable());
        handover.ready();
        mvc.perform(get("/internal/self-update/ready")).andExpect(status().isOk());
        mvc.perform(get("/internal/self-update/ready").with(req -> { req.setRemoteAddr("10.0.0.5"); return req; }))
                .andExpect(status().isForbidden());
        mvc.perform(get("/internal/self-update/ready").header("X-Forwarded-For", "1.2.3.4"))
                .andExpect(status().isForbidden());

        // Control endpoint requires valid secret, loopback, and no X-Forwarded-For.
        mvc.perform(post("/internal/self-update/activate")).andExpect(status().isForbidden());
        mvc.perform(post("/internal/self-update/activate").header("X-Handover-Secret", "wrong"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/self-update/activate")
                .header("X-Handover-Secret", "handover-secret")
                .header("X-Forwarded-For", "127.0.0.1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/self-update/activate")
                .header("X-Handover-Secret", "handover-secret")
                .with(req -> { req.setRemoteAddr("192.168.1.10"); return req; }))
                .andExpect(status().isForbidden());

        // Activate -> API requests succeed -> pause -> idle.
        mvc.perform(post("/internal/self-update/activate").header("X-Handover-Secret", "handover-secret"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/ping").header("X-Deploy-Token", "api-secret"))
                .andExpect(status().isOk()).andExpect(content().string("pong"));
        mvc.perform(post("/internal/self-update/idle").header("X-Handover-Secret", "handover-secret"))
                .andExpect(status().isConflict());
        mvc.perform(post("/internal/self-update/pause").header("X-Handover-Secret", "handover-secret"))
                .andExpect(status().isOk());
        mvc.perform(post("/internal/self-update/idle").header("X-Handover-Secret", "handover-secret"))
                .andExpect(status().isOk());

        // Pausing a WARMING console aborts it so activate returns 409 and /api/* returns 503.
        ConsoleHandover warming2 = new ConsoleHandover(props);
        MockMvc mvc2 = MockMvcBuilders.standaloneSetup(new ConsoleHandoverController(warming2, props), new DummyApiController())
                .addFilters(new ApiTokenFilter(props), new ConsoleHandoverFilter(warming2))
                .build();
        mvc2.perform(post("/internal/self-update/pause").header("X-Handover-Secret", "handover-secret"))
                .andExpect(status().isOk());
        mvc2.perform(post("/internal/self-update/activate").header("X-Handover-Secret", "handover-secret"))
                .andExpect(status().isConflict());
        mvc2.perform(get("/api/ping").header("X-Deploy-Token", "api-secret"))
                .andExpect(status().isServiceUnavailable());
    }
}
