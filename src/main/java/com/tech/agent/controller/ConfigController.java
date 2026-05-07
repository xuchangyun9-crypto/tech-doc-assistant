package com.tech.agent.controller;

import com.tech.agent.config.AgentProperties;
import com.tech.agent.config.ConfigPersistenceService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/config")
public class ConfigController {

    @Autowired
    private AgentProperties agentProperties;

    @Autowired
    private ConfigPersistenceService configPersistenceService;

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig() {
        Map<String, Object> config = new LinkedHashMap<>();

        Map<String, Object> crawler = new LinkedHashMap<>();
        List<Map<String, Object>> sites = new ArrayList<>();
        for (AgentProperties.SiteConfig sc : agentProperties.getCrawler().getSites()) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("name", sc.getName());
            s.put("entryUrl", sc.getEntryUrl());
            s.put("allowedDomains", sc.getAllowedDomains());
            s.put("maxDepth", sc.getMaxDepth());
            s.put("recrawl", sc.isRecrawl());
            Map<String, Object> siteLogin = new LinkedHashMap<>();
            siteLogin.put("enabled", sc.isLoginEnabled());
            siteLogin.put("loginUrl", sc.getLoginUrl());
            siteLogin.put("actionUrl", sc.getActionUrl());
            siteLogin.put("usernameField", sc.getUsernameField());
            siteLogin.put("passwordField", sc.getPasswordField());
            siteLogin.put("username", sc.getUsername());
            siteLogin.put("password", "");
            siteLogin.put("extractCsrf", sc.isExtractCsrf());
            siteLogin.put("csrfFieldName", sc.getCsrfFieldName());
            s.put("login", siteLogin);
            sites.add(s);
        }
        crawler.put("sites", sites);
        config.put("crawler", crawler);

        Map<String, Object> localProject = new LinkedHashMap<>();
        localProject.put("rootPath", agentProperties.getLocalProject().getRootPath());
        config.put("localProject", localProject);

        Map<String, Object> knowledgeBase = new LinkedHashMap<>();
        knowledgeBase.put("indexPath", agentProperties.getKnowledgeBase().getIndexPath());
        knowledgeBase.put("documentRoot", agentProperties.getKnowledgeBase().getDocumentRoot());
        config.put("knowledgeBase", knowledgeBase);

        Map<String, Object> llm = new LinkedHashMap<>();
        agentProperties.getLlm().getActiveModel();
        llm.put("enabled", agentProperties.getLlm().isEnabled());
        llm.put("baseUrl", agentProperties.getLlm().getBaseUrl());
        llm.put("apiKey", "");
        llm.put("model", agentProperties.getLlm().getModel());
        llm.put("maxTokens", agentProperties.getLlm().getMaxTokens());
        llm.put("temperature", agentProperties.getLlm().getTemperature());
        llm.put("activeModelName", agentProperties.getLlm().getActiveModelName());
        List<Map<String, Object>> models = new ArrayList<>();
        for (AgentProperties.ModelConfig modelConfig : agentProperties.getLlm().getModels()) {
            Map<String, Object> modelMap = new LinkedHashMap<>();
            modelMap.put("name", modelConfig.getName());
            modelMap.put("baseUrl", modelConfig.getBaseUrl());
            modelMap.put("apiKey", "");
            modelMap.put("model", modelConfig.getModel());
            modelMap.put("maxTokens", modelConfig.getMaxTokens());
            modelMap.put("temperature", modelConfig.getTemperature());
            models.add(modelMap);
        }
        llm.put("models", models);
        llm.put("systemPrompt", agentProperties.getLlm().getSystemPrompt());
        config.put("llm", llm);

        return ResponseEntity.ok(config);
    }

    @PostMapping("/llm/active-model")
    public ResponseEntity<Map<String, Object>> switchActiveModel(@RequestBody Map<String, String> request) {
        String modelName = request.get("name");
        agentProperties.getLlm().switchActiveModel(modelName);
        configPersistenceService.saveConfig();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "ok");
        result.put("activeModelName", agentProperties.getLlm().getActiveModelName());
        result.put("model", agentProperties.getLlm().getModel());
        result.put("baseUrl", agentProperties.getLlm().getBaseUrl());
        return ResponseEntity.ok(result);
    }

    @PostMapping
    public ResponseEntity<Map<String, String>> saveConfig(@RequestBody Map<String, Object> configData) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> crawlerData = (Map<String, Object>) configData.get("crawler");
            if (crawlerData != null) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> sitesData = (List<Map<String, Object>>) crawlerData.get("sites");
                if (sitesData != null) {
                    agentProperties.getCrawler().getSites().clear();
                    for (Map<String, Object> sd : sitesData) {
                        AgentProperties.SiteConfig site = new AgentProperties.SiteConfig();
                        site.setName((String) sd.getOrDefault("name", ""));
                        site.setEntryUrl((String) sd.getOrDefault("entryUrl", ""));
                        site.setAllowedDomains((List<String>) sd.getOrDefault("allowedDomains", new ArrayList<>()));
                        Object maxDepthObj = sd.get("maxDepth");
                        site.setMaxDepth(maxDepthObj instanceof Number ? ((Number) maxDepthObj).intValue() : 2);
                        site.setRecrawl(Boolean.TRUE.equals(sd.get("recrawl")));
                        @SuppressWarnings("unchecked")
                        Map<String, Object> siteLoginData = (Map<String, Object>) sd.get("login");
                        if (siteLoginData != null) {
                            site.setLoginEnabled(Boolean.TRUE.equals(siteLoginData.get("enabled")));
                            site.setLoginUrl((String) siteLoginData.getOrDefault("loginUrl", ""));
                            site.setActionUrl((String) siteLoginData.getOrDefault("actionUrl", ""));
                            site.setUsernameField((String) siteLoginData.getOrDefault("usernameField", "username"));
                            site.setPasswordField((String) siteLoginData.getOrDefault("passwordField", "password"));
                            site.setUsername((String) siteLoginData.getOrDefault("username", ""));
                            String sitePassword = (String) siteLoginData.get("password");
                            if (sitePassword != null && !sitePassword.isEmpty()) {
                                site.setPassword(sitePassword);
                            }
                            site.setExtractCsrf(Boolean.TRUE.equals(siteLoginData.getOrDefault("extractCsrf", true)));
                            site.setCsrfFieldName((String) siteLoginData.getOrDefault("csrfFieldName", "_csrf"));
                        }
                        agentProperties.getCrawler().getSites().add(site);
                    }
                }
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> lpData = (Map<String, Object>) configData.get("localProject");
            if (lpData != null) {
                agentProperties.getLocalProject().setRootPath((String) lpData.getOrDefault("rootPath", ""));
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> kbData = (Map<String, Object>) configData.get("knowledgeBase");
            if (kbData != null) {
                agentProperties.getKnowledgeBase().setIndexPath((String) kbData.getOrDefault("indexPath", "./data/index"));
                agentProperties.getKnowledgeBase().setDocumentRoot((String) kbData.getOrDefault("documentRoot", "./data/docs"));
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> llmData = (Map<String, Object>) configData.get("llm");
            if (llmData != null) {
                agentProperties.getLlm().setEnabled(Boolean.TRUE.equals(llmData.get("enabled")));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> modelsData = (List<Map<String, Object>>) llmData.get("models");
                if (modelsData != null && !modelsData.isEmpty()) {
                    Map<String, String> oldApiKeys = new HashMap<>();
                    for (AgentProperties.ModelConfig oldModel : agentProperties.getLlm().getModels()) {
                        oldApiKeys.put(oldModel.getName(), oldModel.getApiKey());
                    }
                    List<AgentProperties.ModelConfig> newModels = new ArrayList<>();
                    for (Map<String, Object> md : modelsData) {
                        AgentProperties.ModelConfig modelConfig = new AgentProperties.ModelConfig();
                        String name = (String) md.getOrDefault("name", "default");
                        modelConfig.setName(name == null || name.trim().isEmpty() ? "default" : name.trim());
                        modelConfig.setBaseUrl((String) md.getOrDefault("baseUrl", "https://api.openai.com/v1"));
                        String modelApiKey = (String) md.get("apiKey");
                        if (modelApiKey != null && !modelApiKey.isEmpty()) {
                            modelConfig.setApiKey(modelApiKey);
                        } else if (oldApiKeys.containsKey(modelConfig.getName())) {
                            modelConfig.setApiKey(oldApiKeys.get(modelConfig.getName()));
                        }
                        modelConfig.setModel((String) md.getOrDefault("model", "gpt-3.5-turbo"));
                        Object modelMaxTokensObj = md.get("maxTokens");
                        modelConfig.setMaxTokens(modelMaxTokensObj instanceof Number ? ((Number) modelMaxTokensObj).intValue() : 2048);
                        Object modelTempObj = md.get("temperature");
                        modelConfig.setTemperature(modelTempObj instanceof Number ? ((Number) modelTempObj).doubleValue() : 0.7);
                        newModels.add(modelConfig);
                    }
                    agentProperties.getLlm().setModels(newModels);
                    agentProperties.getLlm().setActiveModelName((String) llmData.getOrDefault("activeModelName", newModels.get(0).getName()));
                    agentProperties.getLlm().switchActiveModel(agentProperties.getLlm().getActiveModelName());
                } else {
                    agentProperties.getLlm().setBaseUrl((String) llmData.getOrDefault("baseUrl", "https://api.openai.com/v1"));
                    String apiKey = (String) llmData.get("apiKey");
                    if (apiKey != null && !apiKey.isEmpty()) {
                        agentProperties.getLlm().setApiKey(apiKey);
                    }
                    agentProperties.getLlm().setModel((String) llmData.getOrDefault("model", "gpt-3.5-turbo"));
                    Object maxTokensObj = llmData.get("maxTokens");
                    agentProperties.getLlm().setMaxTokens(maxTokensObj instanceof Number ? ((Number) maxTokensObj).intValue() : 2048);
                    Object tempObj = llmData.get("temperature");
                    agentProperties.getLlm().setTemperature(tempObj instanceof Number ? ((Number) tempObj).doubleValue() : 0.7);
                    agentProperties.getLlm().setModels(new ArrayList<>());
                    agentProperties.getLlm().ensureDefaultModel();
                }
                agentProperties.getLlm().setSystemPrompt((String) llmData.getOrDefault("systemPrompt",
                        "你是一个技术文档助手。根据检索到的文档和代码信息，准确、详细地回答用户的技术问题。如果检索结果不足以回答问题，请如实说明。回答请使用中文。"));
            }

            configPersistenceService.saveConfig();

            Map<String, String> result = new HashMap<>();
            result.put("status", "ok");
            result.put("message", "Configuration saved successfully");
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, String> error = new HashMap<>();
            error.put("status", "error");
            error.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(error);
        }
    }
}
