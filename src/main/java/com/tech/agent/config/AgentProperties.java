package com.tech.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "agent")
public class AgentProperties {
    private CrawlerConfig crawler = new CrawlerConfig();
    private LocalProjectConfig localProject = new LocalProjectConfig();
    private KnowledgeBaseConfig knowledgeBase = new KnowledgeBaseConfig();
    private LlmConfig llm = new LlmConfig();

    public CrawlerConfig getCrawler() {
        return crawler;
    }

    public void setCrawler(CrawlerConfig crawler) {
        this.crawler = crawler;
    }

    public LocalProjectConfig getLocalProject() {
        return localProject;
    }

    public void setLocalProject(LocalProjectConfig localProject) {
        this.localProject = localProject;
    }

    public KnowledgeBaseConfig getKnowledgeBase() {
        return knowledgeBase;
    }

    public void setKnowledgeBase(KnowledgeBaseConfig knowledgeBase) {
        this.knowledgeBase = knowledgeBase;
    }

    public LlmConfig getLlm() {
        return llm;
    }

    public void setLlm(LlmConfig llm) {
        this.llm = llm;
    }

    public static class CrawlerConfig {
        private List<SiteConfig> sites = new ArrayList<>();

        public List<SiteConfig> getSites() {
            return sites;
        }

        public void setSites(List<SiteConfig> sites) {
            this.sites = sites;
        }
    }

    public static class SiteConfig {
        private String name;
        private String entryUrl;
        private List<String> allowedDomains = new ArrayList<>();
        private int maxDepth = 2;
        private boolean recrawl = false;
        private boolean loginEnabled = false;
        private String loginUrl = "";
        private String actionUrl = "";
        private String usernameField = "username";
        private String passwordField = "password";
        private String username = "";
        private String password = "";
        private boolean extractCsrf = true;
        private String csrfFieldName = "_csrf";

        public SiteConfig() {
        }

        public SiteConfig(String name, String entryUrl, List<String> allowedDomains, int maxDepth) {
            this.name = name;
            this.entryUrl = entryUrl;
            this.allowedDomains = allowedDomains;
            this.maxDepth = maxDepth;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getEntryUrl() {
            return entryUrl;
        }

        public void setEntryUrl(String entryUrl) {
            this.entryUrl = entryUrl;
        }

        public List<String> getAllowedDomains() {
            return allowedDomains;
        }

        public void setAllowedDomains(List<String> allowedDomains) {
            this.allowedDomains = allowedDomains;
        }

        public int getMaxDepth() {
            return maxDepth;
        }

        public void setMaxDepth(int maxDepth) {
            this.maxDepth = maxDepth;
        }

        public boolean isRecrawl() {
            return recrawl;
        }

        public void setRecrawl(boolean recrawl) {
            this.recrawl = recrawl;
        }

        public boolean isLoginEnabled() {
            return loginEnabled;
        }

        public void setLoginEnabled(boolean loginEnabled) {
            this.loginEnabled = loginEnabled;
        }

        public String getLoginUrl() {
            return loginUrl;
        }

        public void setLoginUrl(String loginUrl) {
            this.loginUrl = loginUrl;
        }

        public String getActionUrl() {
            return actionUrl;
        }

        public void setActionUrl(String actionUrl) {
            this.actionUrl = actionUrl;
        }

        public String getUsernameField() {
            return usernameField;
        }

        public void setUsernameField(String usernameField) {
            this.usernameField = usernameField;
        }

        public String getPasswordField() {
            return passwordField;
        }

        public void setPasswordField(String passwordField) {
            this.passwordField = passwordField;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public boolean isExtractCsrf() {
            return extractCsrf;
        }

        public void setExtractCsrf(boolean extractCsrf) {
            this.extractCsrf = extractCsrf;
        }

        public String getCsrfFieldName() {
            return csrfFieldName;
        }

        public void setCsrfFieldName(String csrfFieldName) {
            this.csrfFieldName = csrfFieldName;
        }
    }

    public static class LocalProjectConfig {
        private String rootPath = "";

        public String getRootPath() {
            return rootPath;
        }

        public void setRootPath(String rootPath) {
            this.rootPath = rootPath;
        }
    }

    public static class KnowledgeBaseConfig {
        private String indexPath = "./data/index";
        private String documentRoot = "./data/docs";

        public String getIndexPath() {
            return indexPath;
        }

        public void setIndexPath(String indexPath) {
            this.indexPath = indexPath;
        }

        public String getDocumentRoot() {
            return documentRoot;
        }

        public void setDocumentRoot(String documentRoot) {
            this.documentRoot = documentRoot;
        }
    }

    public static class LlmConfig {
        private boolean enabled = false;
        private String baseUrl = "https://api.openai.com/v1";
        private String apiKey = "";
        private String model = "gpt-3.5-turbo";
        private int maxTokens = 2048;
        private double temperature = 0.7;
        private String activeModelName = "default";
        private List<ModelConfig> models = new ArrayList<>();
        private String systemPrompt = "你是一个技术文档助手。根据检索到的文档和代码信息，准确、详细地回答用户的技术问题。如果检索结果不足以回答问题，请如实说明。";

        public ModelConfig getActiveModel() {
            ensureDefaultModel();
            for (ModelConfig modelConfig : models) {
                if (modelConfig.getName() != null && modelConfig.getName().equals(activeModelName)) {
                    return modelConfig;
                }
            }
            ModelConfig first = models.get(0);
            activeModelName = first.getName();
            applyModel(first);
            return first;
        }

        public void switchActiveModel(String modelName) {
            ensureDefaultModel();
            if (modelName == null || modelName.trim().isEmpty()) {
                return;
            }
            for (ModelConfig modelConfig : models) {
                if (modelName.equals(modelConfig.getName())) {
                    activeModelName = modelName;
                    applyModel(modelConfig);
                    return;
                }
            }
        }

        public void ensureDefaultModel() {
            if (models == null) {
                models = new ArrayList<>();
            }
            if (models.isEmpty()) {
                ModelConfig defaultModel = new ModelConfig();
                defaultModel.setName(activeModelName != null && !activeModelName.trim().isEmpty() ? activeModelName : "default");
                defaultModel.setBaseUrl(baseUrl);
                defaultModel.setApiKey(apiKey);
                defaultModel.setModel(model);
                defaultModel.setMaxTokens(maxTokens);
                defaultModel.setTemperature(temperature);
                models.add(defaultModel);
                activeModelName = defaultModel.getName();
            }
        }

        public void applyModel(ModelConfig modelConfig) {
            if (modelConfig == null) {
                return;
            }
            this.baseUrl = modelConfig.getBaseUrl();
            this.apiKey = modelConfig.getApiKey();
            this.model = modelConfig.getModel();
            this.maxTokens = modelConfig.getMaxTokens();
            this.temperature = modelConfig.getTemperature();
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public int getMaxTokens() {
            return maxTokens;
        }

        public void setMaxTokens(int maxTokens) {
            this.maxTokens = maxTokens;
        }

        public double getTemperature() {
            return temperature;
        }

        public void setTemperature(double temperature) {
            this.temperature = temperature;
        }

        public String getSystemPrompt() {
            return systemPrompt;
        }

        public void setSystemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
        }

        public String getActiveModelName() {
            return activeModelName;
        }

        public void setActiveModelName(String activeModelName) {
            this.activeModelName = activeModelName;
        }

        public List<ModelConfig> getModels() {
            ensureDefaultModel();
            return models;
        }

        public void setModels(List<ModelConfig> models) {
            this.models = models;
        }
    }

    public static class ModelConfig {
        private String name = "default";
        private String baseUrl = "https://api.openai.com/v1";
        private String apiKey = "";
        private String model = "gpt-3.5-turbo";
        private int maxTokens = 2048;
        private double temperature = 0.7;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
    }
}
