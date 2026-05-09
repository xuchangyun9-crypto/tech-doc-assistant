package com.tech.agent.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tech.agent.config.AgentProperties;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@Service
public class LlmService {
    private static final Logger log = LoggerFactory.getLogger(LlmService.class);

    private static final int CONNECT_TIMEOUT = 30000;
    private static final int SOCKET_TIMEOUT = 120000;
    private static final int MAX_RETRY = 2;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private AgentProperties agentProperties;

    public static class ChatMessage {
        private String role;
        private String content;
        private String reasoningContent;
        private List<ToolCall> toolCalls;
        private String toolCallId;

        public ChatMessage() {
        }

        public ChatMessage(String role, String content) {
            this.role = role;
            this.content = content;
        }

        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public String getReasoningContent() { return reasoningContent; }
        public void setReasoningContent(String reasoningContent) { this.reasoningContent = reasoningContent; }
        public List<ToolCall> getToolCalls() { return toolCalls; }
        public void setToolCalls(List<ToolCall> toolCalls) { this.toolCalls = toolCalls; }
        public String getToolCallId() { return toolCallId; }
        public void setToolCallId(String toolCallId) { this.toolCallId = toolCallId; }
    }

    public static class ToolCall {
        private String id;
        private String name;
        private String arguments;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getArguments() { return arguments; }
        public void setArguments(String arguments) { this.arguments = arguments; }
    }

    public static class ChatResult {
        private ChatMessage message;
        private String finishReason;

        public ChatMessage getMessage() { return message; }
        public void setMessage(ChatMessage message) { this.message = message; }
        public String getFinishReason() { return finishReason; }
        public void setFinishReason(String finishReason) { this.finishReason = finishReason; }
    }

    private CloseableHttpClient createHttpClient() {
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(CONNECT_TIMEOUT)
                .setSocketTimeout(SOCKET_TIMEOUT)
                .setConnectionRequestTimeout(CONNECT_TIMEOUT)
                .build();
        return HttpClients.custom()
                .setDefaultRequestConfig(requestConfig)
                .build();
    }

    public ChatResult chat(List<ChatMessage> messages, List<Object> tools) {
        AgentProperties.LlmConfig llmConfig = agentProperties.getLlm();
        llmConfig.getActiveModel();
        if (!llmConfig.isEnabled()) {
            throw new RuntimeException("LLM is not enabled. Please configure it in settings.");
        }

        Exception lastException = null;
        for (int attempt = 0; attempt <= MAX_RETRY; attempt++) {
            try {
                if (attempt > 0) {
                    log.info("LLM retry attempt {}/{}", attempt, MAX_RETRY);
                    Thread.sleep(2000L * attempt);
                }
                return doChat(messages, tools, llmConfig);
            } catch (RuntimeException e) {
                lastException = e;
                String msg = e.getMessage();
                if (msg != null && (msg.contains("502") || msg.contains("503") || msg.contains("429") || msg.contains("504"))) {
                    log.warn("LLM API retryable error (attempt {}): {}", attempt + 1, msg);
                    continue;
                }
                throw e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("LLM call interrupted", e);
            }
        }
        throw new RuntimeException("LLM API failed after " + (MAX_RETRY + 1) + " attempts", lastException);
    }

    private ChatResult doChat(List<ChatMessage> messages, List<Object> tools, AgentProperties.LlmConfig llmConfig) {
        try {
            String url = llmConfig.getBaseUrl().replaceAll("/+$", "") + "/chat/completions";

            ObjectNode requestBody = objectMapper.createObjectNode();
            requestBody.put("model", llmConfig.getModel());
            requestBody.put("max_tokens", llmConfig.getMaxTokens());
            requestBody.put("temperature", llmConfig.getTemperature());
            requestBody.put("stream", false);

            ArrayNode messagesNode = objectMapper.createArrayNode();
            for (ChatMessage msg : messages) {
                ObjectNode msgNode = objectMapper.createObjectNode();
                msgNode.put("role", msg.getRole());
                if (msg.getContent() != null) {
                    msgNode.put("content", msg.getContent());
                } else {
                    msgNode.putNull("content");
                }
                if (msg.getReasoningContent() != null) {
                    msgNode.put("reasoning_content", msg.getReasoningContent());
                }
                if (msg.getToolCallId() != null) {
                    msgNode.put("tool_call_id", msg.getToolCallId());
                }
                if (msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
                    ArrayNode tcNode = objectMapper.createArrayNode();
                    for (ToolCall tc : msg.getToolCalls()) {
                        ObjectNode tcObj = objectMapper.createObjectNode();
                        tcObj.put("id", tc.getId());
                        tcObj.put("type", "function");
                        ObjectNode fnObj = objectMapper.createObjectNode();
                        fnObj.put("name", tc.getName());
                        fnObj.put("arguments", tc.getArguments());
                        tcObj.set("function", fnObj);
                        tcNode.add(tcObj);
                    }
                    msgNode.set("tool_calls", tcNode);
                }
                messagesNode.add(msgNode);
            }
            requestBody.set("messages", messagesNode);

            if (tools != null && !tools.isEmpty()) {
                ArrayNode toolsNode = objectMapper.createArrayNode();
                for (Object tool : tools) {
                    toolsNode.add(objectMapper.valueToTree(tool));
                }
                requestBody.set("tools", toolsNode);
            }

            String jsonBody = objectMapper.writeValueAsString(requestBody);
            log.debug("LLM request: {}", jsonBody.length() > 500 ? jsonBody.substring(0, 500) + "..." : jsonBody);

            HttpPost httpPost = new HttpPost(url);
            httpPost.setHeader("Content-Type", "application/json");
            httpPost.setHeader("Authorization", "Bearer " + llmConfig.getApiKey());
            httpPost.setEntity(new StringEntity(jsonBody, StandardCharsets.UTF_8));

            try (CloseableHttpClient httpClient = createHttpClient();
                 CloseableHttpResponse response = httpClient.execute(httpPost)) {

                int statusCode = response.getStatusLine().getStatusCode();
                String responseBody = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);

                if (statusCode != 200) {
                    log.error("LLM API error: status={}, body={}", statusCode, responseBody.length() > 500 ? responseBody.substring(0, 500) : responseBody);
                    String errorMessage = parseApiErrorMessage(responseBody);
                    if (isTokenLimitError(statusCode, responseBody)) {
                        throw new TokenLimitExceededException(errorMessage);
                    }
                    throw new RuntimeException("LLM API returned status " + statusCode + ": " + errorMessage);
                }

                JsonNode root = objectMapper.readTree(responseBody);
                JsonNode choices = root.get("choices");
                if (choices == null || choices.size() == 0) {
                    throw new RuntimeException("LLM API returned no choices");
                }

                JsonNode choice = choices.get(0);
                JsonNode messageNode = choice.get("message");
                String finishReason = choice.has("finish_reason") ? choice.get("finish_reason").asText() : "stop";

                ChatResult result = new ChatResult();
                ChatMessage resultMessage = new ChatMessage();
                resultMessage.setRole(messageNode.get("role").asText());
                resultMessage.setContent(messageNode.has("content") && !messageNode.get("content").isNull()
                        ? messageNode.get("content").asText() : null);
                resultMessage.setReasoningContent(messageNode.has("reasoning_content") && !messageNode.get("reasoning_content").isNull()
                        ? messageNode.get("reasoning_content").asText() : null);

                if (messageNode.has("tool_calls") && !messageNode.get("tool_calls").isNull()) {
                    List<ToolCall> toolCalls = new ArrayList<>();
                    for (JsonNode tcNode : messageNode.get("tool_calls")) {
                        ToolCall tc = new ToolCall();
                        tc.setId(tcNode.get("id").asText());
                        JsonNode fnNode = tcNode.get("function");
                        tc.setName(fnNode.get("name").asText());
                        tc.setArguments(fnNode.get("arguments").asText());
                        toolCalls.add(tc);
                    }
                    resultMessage.setToolCalls(toolCalls);
                }

                result.setMessage(resultMessage);
                result.setFinishReason(finishReason);

                log.debug("LLM response: finishReason={}, toolCalls={}", finishReason,
                        resultMessage.getToolCalls() != null ? resultMessage.getToolCalls().size() : 0);

                return result;
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.error("LLM API call failed", e);
            throw new RuntimeException("LLM API call failed: " + e.getMessage(), e);
        }
    }

    public List<Object> buildTools() {
        List<Object> tools = new ArrayList<>();

        tools.add(createTool("search_documents", "Search documentation and return compact candidate chunks only. The result includes document_url, chunk_index, chunk_count, title, URL, score, and relevant snippets. Do not treat snippets as full context; call read_document_chunk with document_url and chunk_index when detailed evidence is needed before answering.",
                "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"description\":\"Search query for documentation. Can be a technology name, API name, feature description, or concept. Examples: 'RestTemplate usage', 'how to get current logged-in user', 'organization structure API', 'Spring Security authentication', 'Redis configuration'\"},\"max_results\":{\"type\":\"integer\",\"description\":\"Maximum number of candidate documents to return\",\"default\":5}},\"required\":[\"query\"]}"));

        tools.add(createTool("read_document_chunk", "Read one or more complete documentation chunks from a previously returned search_documents result. Use document_url and chunk_index from search_documents. Set window to include neighboring chunks when the answer depends on surrounding context.",
                "{\"type\":\"object\",\"properties\":{\"document_url\":{\"type\":\"string\",\"description\":\"The document_url value returned by search_documents.\"},\"chunk_index\":{\"type\":\"integer\",\"description\":\"The chunk_index value returned by search_documents, zero-based.\"},\"window\":{\"type\":\"integer\",\"description\":\"Number of neighboring chunks to include on each side. Use 0 for exact chunk, 1 for surrounding context.\",\"default\":1}},\"required\":[\"document_url\",\"chunk_index\"]}"));

        tools.add(createTool("search_code", "Search the local project code snippets. Use this to find how a specific component, class, or API is actually used in the user's project code.",
                "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"description\":\"Search query for code. Can be a class name, method name, annotation, or concept. Examples: 'RestTemplate', 'getCurrentUser', '@PreAuthorize', 'OrganizationService'\"},\"max_results\":{\"type\":\"integer\",\"description\":\"Maximum number of results to return\",\"default\":5}},\"required\":[\"query\"]}"));

        tools.add(createTool("get_project_info", "Get the analyzed project information including dependencies, components, and architecture overview.",
                "{\"type\":\"object\",\"properties\":{\"info_type\":{\"type\":\"string\",\"description\":\"Type of project info to retrieve: 'dependencies', 'components', 'architecture', or 'all'\",\"enum\":[\"dependencies\",\"components\",\"architecture\",\"all\"],\"default\":\"all\"}},\"required\":[\"info_type\"]}"));

        tools.add(createTool("read_file", "Read the full content of a source file from the local project. Use this when search_code returns a file path and you need to see the complete file content to understand the full implementation.",
                "{\"type\":\"object\",\"properties\":{\"file_path\":{\"type\":\"string\",\"description\":\"Absolute path or relative path of the file to read. This should be the file path returned by search_code results.\"},\"start_line\":{\"type\":\"integer\",\"description\":\"Optional starting line number (1-based). Use this to read a specific section of a large file.\",\"default\":1},\"end_line\":{\"type\":\"integer\",\"description\":\"Optional ending line number (1-based, inclusive). Use this to read a specific section of a large file.\",\"default\":0}},\"required\":[\"file_path\"]}"));

        return tools;
    }

    private Object createTool(String name, String description, String parametersJson) {
        try {
            ObjectNode tool = objectMapper.createObjectNode();
            tool.put("type", "function");

            ObjectNode function = objectMapper.createObjectNode();
            function.put("name", name);
            function.put("description", description);
            function.set("parameters", objectMapper.readTree(parametersJson));

            tool.set("function", function);
            return objectMapper.treeToValue(tool, Object.class);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private String parseApiErrorMessage(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            if (root.has("error")) {
                JsonNode error = root.get("error");
                if (error.has("message")) {
                    return error.get("message").asText();
                }
                if (error.isTextual()) {
                    return error.asText();
                }
            }
            if (root.has("message")) {
                return root.get("message").asText();
            }
        } catch (Exception ignored) {}
        return responseBody.length() > 200 ? responseBody.substring(0, 200) + "..." : responseBody;
    }

    private boolean isTokenLimitError(int statusCode, String responseBody) {
        String lower = responseBody.toLowerCase();
        return lower.contains("context_length_exceeded")
                || lower.contains("maximum context length")
                || lower.contains("max_tokens")
                || lower.contains("token limit")
                || lower.contains("too many tokens")
                || lower.contains("exceeds the maximum")
                || lower.contains("request too large")
                || (statusCode == 400 && lower.contains("token"));
    }

    public static class TokenLimitExceededException extends RuntimeException {
        public TokenLimitExceededException(String message) {
            super(message);
        }
    }
}
