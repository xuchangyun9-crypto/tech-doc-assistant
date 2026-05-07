package com.tech.agent.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tech.agent.knowledge.IndexManager;
import com.tech.agent.qa.AnswerService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@RestController
@RequestMapping("/api/qa")
public class QaController {

    @Autowired
    private AnswerService answerService;

    @Autowired
    private IndexManager indexManager;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @PostMapping("/ask")
    public ResponseEntity<Map<String, String>> ask(@RequestBody Map<String, String> request) {
        String question = request.get("question");
        if (question == null || question.trim().isEmpty()) {
            Map<String, String> error = new HashMap<>();
            error.put("error", "Question is required");
            return ResponseEntity.badRequest().body(error);
        }

        String answer = answerService.answer(question);

        Map<String, String> result = new HashMap<>();
        result.put("question", question);
        result.put("answer", answer);
        return ResponseEntity.ok(result);
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam String question) {
        SseEmitter emitter = new SseEmitter(300000L);

        executor.execute(() -> {
            try {
                String answer = answerService.answer(question, event -> {
                    try {
                        Map<String, String> data = new HashMap<>();
                        data.put("type", event.getType());
                        data.put("content", event.getContent());
                        emitter.send(SseEmitter.event()
                                .name("message")
                                .data(objectMapper.writeValueAsString(data)));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });

                Map<String, String> doneData = new HashMap<>();
                doneData.put("type", "done");
                doneData.put("content", answer);
                emitter.send(SseEmitter.event()
                        .name("message")
                        .data(objectMapper.writeValueAsString(doneData)));
                emitter.complete();
            } catch (Exception e) {
                try {
                    Map<String, String> errorData = new HashMap<>();
                    errorData.put("type", "error");
                    errorData.put("content", e.getMessage());
                    emitter.send(SseEmitter.event()
                            .name("message")
                            .data(objectMapper.writeValueAsString(errorData)));
                } catch (Exception ignored) {}
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    @GetMapping("/search")
    public ResponseEntity<List<Map<String, Object>>> search(@RequestParam String keyword,
                                                            @RequestParam(defaultValue = "10") int maxResults) {
        List<IndexManager.SearchHit> hits = indexManager.search(keyword, maxResults);
        List<Map<String, Object>> results = new ArrayList<>();
        for (IndexManager.SearchHit hit : hits) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("title", hit.getTitle());
            map.put("url", hit.getUrl());
            map.put("type", hit.getType());
            map.put("kind", hit.getKind());
            map.put("className", hit.getClassName());
            map.put("methodName", hit.getMethodName());
            map.put("startLine", hit.getStartLine());
            map.put("endLine", hit.getEndLine());
            map.put("componentName", hit.getComponentName());
            map.put("score", hit.getScore());
            String content = hit.getContent();
            if (content != null && content.length() > 200) {
                content = content.substring(0, 200) + "...";
            }
            map.put("content", content);
            results.add(map);
        }
        return ResponseEntity.ok(results);
    }
}
