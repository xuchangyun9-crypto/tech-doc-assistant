package com.tech.agent.controller;

import com.tech.agent.analyzer.AnalysisService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/analysis")
public class AnalysisController {

    @Autowired
    private AnalysisService analysisService;

    @PostMapping("/start")
    public ResponseEntity<Map<String, String>> startAnalysis() {
        String taskId = analysisService.startAnalysis();
        Map<String, String> result = new HashMap<>();
        result.put("taskId", taskId);
        result.put("status", "started");
        return ResponseEntity.ok(result);
    }

    @GetMapping("/task/{taskId}/status")
    public ResponseEntity<Map<String, Object>> getTaskStatus(@PathVariable String taskId) {
        AnalysisService.AnalysisTaskInfo taskInfo = analysisService.getTaskStatus(taskId);
        if (taskInfo == null) {
            Map<String, Object> error = new HashMap<>();
            error.put("status", "not_found");
            error.put("message", "Task not found: " + taskId);
            return ResponseEntity.status(404).body(error);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", taskInfo.getTaskId());
        result.put("status", taskInfo.getStatus());
        result.put("message", taskInfo.getMessage());
        result.put("startTime", taskInfo.getStartTime());
        result.put("endTime", taskInfo.getEndTime());
        result.put("logs", taskInfo.getLogs());
        return ResponseEntity.ok(result);
    }

    @GetMapping("/result")
    public ResponseEntity<AnalysisService.ProjectAnalysisResult> getAnalysisResult() {
        AnalysisService.ProjectAnalysisResult result = analysisService.getLastResult();
        if (result == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(result);
    }
}
