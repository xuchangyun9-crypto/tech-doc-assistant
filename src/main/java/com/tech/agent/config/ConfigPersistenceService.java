package com.tech.agent.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.representer.Representer;

import javax.annotation.PostConstruct;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

@Component
public class ConfigPersistenceService {
    private static final Logger log = LoggerFactory.getLogger(ConfigPersistenceService.class);

    private static final String CONFIG_DIR = "./config";
    private static final String CONFIG_FILE = "agent-config.yml";

    @Autowired
    private AgentProperties agentProperties;

    @PostConstruct
    public void loadConfig() {
        Path externalConfig = Paths.get(CONFIG_DIR, CONFIG_FILE);
        if (Files.exists(externalConfig)) {
            try (InputStream is = Files.newInputStream(externalConfig)) {
                Yaml yaml = new Yaml();
                Map<String, Object> data = yaml.load(is);
                if (data != null && data.containsKey("agent")) {
                    applyConfig((Map<String, Object>) data.get("agent"));
                    log.info("Loaded external config from {}", externalConfig);
                }
            } catch (Exception e) {
                log.warn("Failed to load external config, using defaults", e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void applyConfig(Map<String, Object> agentData) {
        if (agentData.containsKey("crawler")) {
            Map<String, Object> crawlerData = (Map<String, Object>) agentData.get("crawler");
            if (crawlerData.containsKey("sites")) {
                agentProperties.getCrawler().getSites().clear();
                for (Map<String, Object> siteData : (Iterable<Map<String, Object>>) crawlerData.get("sites")) {
                    AgentProperties.SiteConfig site = new AgentProperties.SiteConfig();
                    site.setName((String) siteData.getOrDefault("name", ""));
                    site.setEntryUrl((String) siteData.getOrDefault("entryUrl", ""));
                    site.setAllowedDomains((java.util.List<String>) siteData.getOrDefault("allowedDomains", new java.util.ArrayList<>()));
                    site.setMaxDepth(((Number) siteData.getOrDefault("maxDepth", 2)).intValue());
                    site.setRecrawl((Boolean) siteData.getOrDefault("recrawl", false));
                    Map<String, Object> siteLoginData = (Map<String, Object>) siteData.get("login");
                    if (siteLoginData != null) {
                        applySiteLogin(site, siteLoginData);
                    }
                    agentProperties.getCrawler().getSites().add(site);
                }
            }
        }
        if (agentData.containsKey("localProject")) {
            Map<String, Object> lpData = (Map<String, Object>) agentData.get("localProject");
            agentProperties.getLocalProject().setRootPath((String) lpData.getOrDefault("rootPath", ""));
        }
        if (agentData.containsKey("knowledgeBase")) {
            Map<String, Object> kbData = (Map<String, Object>) agentData.get("knowledgeBase");
            agentProperties.getKnowledgeBase().setIndexPath((String) kbData.getOrDefault("indexPath", "./data/index"));
            agentProperties.getKnowledgeBase().setDocumentRoot((String) kbData.getOrDefault("documentRoot", "./data/docs"));
        }
        if (agentData.containsKey("llm")) {
            Map<String, Object> llmData = (Map<String, Object>) agentData.get("llm");
            AgentProperties.LlmConfig llm = agentProperties.getLlm();
            llm.setEnabled((Boolean) llmData.getOrDefault("enabled", false));
            llm.setBaseUrl((String) llmData.getOrDefault("baseUrl", "https://api.openai.com/v1"));
            llm.setApiKey((String) llmData.getOrDefault("apiKey", ""));
            llm.setModel((String) llmData.getOrDefault("model", "gpt-3.5-turbo"));
            llm.setMaxTokens(((Number) llmData.getOrDefault("maxTokens", 2048)).intValue());
            llm.setTemperature(((Number) llmData.getOrDefault("temperature", 0.7)).doubleValue());
            llm.setSystemPrompt((String) llmData.getOrDefault("systemPrompt",
                    "你是一个技术文档助手。根据检索到的文档和代码信息，准确、详细地回答用户的技术问题。如果检索结果不足以回答问题，请如实说明。回答请使用中文。"));
            if (llmData.containsKey("activeModelName")) {
                llm.setActiveModelName((String) llmData.get("activeModelName"));
            }
            Object modelsObject = llmData.get("models");
            if (modelsObject instanceof Iterable) {
                java.util.List<AgentProperties.ModelConfig> models = new java.util.ArrayList<>();
                for (Map<String, Object> modelData : (Iterable<Map<String, Object>>) modelsObject) {
                    AgentProperties.ModelConfig modelConfig = new AgentProperties.ModelConfig();
                    modelConfig.setName((String) modelData.getOrDefault("name", "default"));
                    modelConfig.setBaseUrl((String) modelData.getOrDefault("baseUrl", "https://api.openai.com/v1"));
                    modelConfig.setApiKey((String) modelData.getOrDefault("apiKey", ""));
                    modelConfig.setModel((String) modelData.getOrDefault("model", "gpt-3.5-turbo"));
                    modelConfig.setMaxTokens(((Number) modelData.getOrDefault("maxTokens", 2048)).intValue());
                    modelConfig.setTemperature(((Number) modelData.getOrDefault("temperature", 0.7)).doubleValue());
                    models.add(modelConfig);
                }
                if (!models.isEmpty()) {
                    llm.setModels(models);
                }
            }
            llm.switchActiveModel(llm.getActiveModelName());
        }
    }

    private void applySiteLogin(AgentProperties.SiteConfig site, Map<String, Object> loginData) {
        site.setLoginEnabled((Boolean) loginData.getOrDefault("enabled", false));
        site.setLoginUrl((String) loginData.getOrDefault("loginUrl", ""));
        site.setActionUrl((String) loginData.getOrDefault("actionUrl", ""));
        site.setUsernameField((String) loginData.getOrDefault("usernameField", "username"));
        site.setPasswordField((String) loginData.getOrDefault("passwordField", "password"));
        site.setUsername((String) loginData.getOrDefault("username", ""));
        site.setPassword((String) loginData.getOrDefault("password", ""));
        site.setExtractCsrf((Boolean) loginData.getOrDefault("extractCsrf", true));
        site.setCsrfFieldName((String) loginData.getOrDefault("csrfFieldName", "_csrf"));
    }

    public void saveConfig() {
        try {
            Path configDir = Paths.get(CONFIG_DIR);
            if (!Files.exists(configDir)) {
                Files.createDirectories(configDir);
            }
            Path configFile = configDir.resolve(CONFIG_FILE);

            DumperOptions options = new DumperOptions();
            options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            options.setPrettyFlow(true);
            Representer representer = new Representer(options);
            representer.getPropertyUtils().setSkipMissingProperties(true);
            Yaml yaml = new Yaml(representer, options);

            Map<String, Object> root = new java.util.LinkedHashMap<>();
            Map<String, Object> agent = new java.util.LinkedHashMap<>();

            Map<String, Object> crawler = new java.util.LinkedHashMap<>();
            java.util.List<Map<String, Object>> sites = new java.util.ArrayList<>();
            for (AgentProperties.SiteConfig sc : agentProperties.getCrawler().getSites()) {
                Map<String, Object> s = new java.util.LinkedHashMap<>();
                s.put("name", sc.getName());
                s.put("entryUrl", sc.getEntryUrl());
                s.put("allowedDomains", sc.getAllowedDomains());
                s.put("maxDepth", sc.getMaxDepth());
                s.put("recrawl", sc.isRecrawl());
                Map<String, Object> siteLogin = new java.util.LinkedHashMap<>();
                siteLogin.put("enabled", sc.isLoginEnabled());
                siteLogin.put("loginUrl", sc.getLoginUrl());
                siteLogin.put("actionUrl", sc.getActionUrl());
                siteLogin.put("usernameField", sc.getUsernameField());
                siteLogin.put("passwordField", sc.getPasswordField());
                siteLogin.put("username", sc.getUsername());
                siteLogin.put("password", sc.getPassword());
                siteLogin.put("extractCsrf", sc.isExtractCsrf());
                siteLogin.put("csrfFieldName", sc.getCsrfFieldName());
                s.put("login", siteLogin);
                sites.add(s);
            }
            crawler.put("sites", sites);

            agent.put("crawler", crawler);

            Map<String, Object> localProject = new java.util.LinkedHashMap<>();
            localProject.put("rootPath", agentProperties.getLocalProject().getRootPath());
            agent.put("localProject", localProject);

            Map<String, Object> knowledgeBase = new java.util.LinkedHashMap<>();
            knowledgeBase.put("indexPath", agentProperties.getKnowledgeBase().getIndexPath());
            knowledgeBase.put("documentRoot", agentProperties.getKnowledgeBase().getDocumentRoot());
            agent.put("knowledgeBase", knowledgeBase);

            Map<String, Object> llm = new java.util.LinkedHashMap<>();
            llm.put("enabled", agentProperties.getLlm().isEnabled());
            llm.put("baseUrl", agentProperties.getLlm().getBaseUrl());
            llm.put("apiKey", agentProperties.getLlm().getApiKey());
            llm.put("model", agentProperties.getLlm().getModel());
            llm.put("maxTokens", agentProperties.getLlm().getMaxTokens());
            llm.put("temperature", agentProperties.getLlm().getTemperature());
            llm.put("activeModelName", agentProperties.getLlm().getActiveModelName());
            java.util.List<Map<String, Object>> models = new java.util.ArrayList<>();
            for (AgentProperties.ModelConfig modelConfig : agentProperties.getLlm().getModels()) {
                Map<String, Object> model = new java.util.LinkedHashMap<>();
                model.put("name", modelConfig.getName());
                model.put("baseUrl", modelConfig.getBaseUrl());
                model.put("apiKey", modelConfig.getApiKey());
                model.put("model", modelConfig.getModel());
                model.put("maxTokens", modelConfig.getMaxTokens());
                model.put("temperature", modelConfig.getTemperature());
                models.add(model);
            }
            llm.put("models", models);
            llm.put("systemPrompt", agentProperties.getLlm().getSystemPrompt());
            agent.put("llm", llm);

            root.put("agent", agent);

            try (Writer writer = Files.newBufferedWriter(configFile)) {
                yaml.dump(root, writer);
            }
            log.info("Config saved to {}", configFile);
        } catch (Exception e) {
            log.error("Failed to save config", e);
            throw new RuntimeException("Failed to save config", e);
        }
    }
}
