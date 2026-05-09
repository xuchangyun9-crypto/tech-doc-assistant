package com.tech.agent.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tech.agent.analyzer.AnalysisService;
import com.tech.agent.config.AgentProperties;
import com.tech.agent.knowledge.IndexManager;
import com.tech.agent.llm.LlmService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class AnswerService {
    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);

    private static final int DOC_CHUNK_SIZE = 6000;
    private static final int DOC_CHUNK_OVERLAP = 800;
    private static final int MAX_DIRECT_TOOL_RESULT_LENGTH = 30000;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private AgentProperties agentProperties;

    @Autowired
    private LlmService llmService;

    @Autowired
    private IndexManager indexManager;

    @Autowired
    private AnalysisService analysisService;

    @Autowired
    private ComponentKeywordMatcher keywordMatcher;

    private static final int MAX_TOOL_ROUNDS = 5;

    public static class StreamEvent {
        private String type;
        private String content;

        public StreamEvent() {}

        public StreamEvent(String type, String content) {
            this.type = type;
            this.content = content;
        }

        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
    }

    public String answer(String question) {
        return answer(question, null);
    }

    public String answer(String question, Consumer<StreamEvent> eventConsumer) {
        log.info("Processing question: {}", question);

        if (agentProperties.getLlm().isEnabled()) {
            return answerWithLlm(question, eventConsumer);
        } else {
            if (eventConsumer != null) {
                eventConsumer.accept(new StreamEvent("thinking", "正在使用本地检索模式搜索..."));
            }
            return answerWithLocalSearch(question);
        }
    }

    private void emitEvent(Consumer<StreamEvent> consumer, String type, String content) {
        if (consumer != null) {
            consumer.accept(new StreamEvent(type, content));
        }
    }

    private String answerWithLlm(String question, Consumer<StreamEvent> eventConsumer) {
        try {
            List<LlmService.ChatMessage> messages = new ArrayList<>();

            String systemPrompt = agentProperties.getLlm().getSystemPrompt()
                    + "\n\n工具使用规则：search_documents 只返回候选文档片段和定位信息，不是完整上下文。若问题需要准确依据、步骤、参数、异常原因或代码示例，必须根据 search_documents 返回的 document_url 和 chunk_index 调用 read_document_chunk 精读相关片段后再回答。不要仅凭候选 snippet 猜测。不要把工具调用 XML/DSML/JSON 原文展示给用户，工具调用只用于内部检索。"
                    + "\n\n回答质量规则：用户要求梳理业务逻辑、计算逻辑、流程或代码实现时，必须输出结构化中文回答，至少包含：涉及入口/方法、核心字段、计算步骤、边界条件、依据来源或未找到证据说明。禁止只返回关键词、搜索词、字段名堆砌。如果检索结果不足，必须明确说明未找到完整实现，并列出已经查到的相关线索。";
            LlmService.ChatMessage systemMsg = new LlmService.ChatMessage("system", systemPrompt);
            messages.add(systemMsg);

            LlmService.ChatMessage userMsg = new LlmService.ChatMessage("user", question);
            messages.add(userMsg);

            List<Object> tools = llmService.buildTools();
            StringBuilder accumulatedAnswer = new StringBuilder();

            for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
                log.info("LLM round {}, messages count: {}", round + 1, messages.size());

                if (round == 0) {
                    emitEvent(eventConsumer, "thinking", "🤔 正在思考你的问题...");
                } else {
                    emitEvent(eventConsumer, "thinking", "🔄 继续分析检索结果...");
                }

                LlmService.ChatResult result = llmService.chat(messages, tools);
                LlmService.ChatMessage assistantMessage = result.getMessage();
                normalizeDsmlToolCalls(assistantMessage);

                messages.add(assistantMessage);
                log.info("LLM round {} finishReason={}, contentLength={}, toolCalls={}", round + 1,
                        result.getFinishReason(),
                        assistantMessage.getContent() != null ? assistantMessage.getContent().length() : 0,
                        assistantMessage.getToolCalls() != null ? assistantMessage.getToolCalls().size() : 0);

                if (assistantMessage.getToolCalls() == null || assistantMessage.getToolCalls().isEmpty()) {
                    String content = assistantMessage.getContent();
                    if (content == null || content.trim().isEmpty()) {
                        return accumulatedAnswer.length() > 0 ? accumulatedAnswer.toString() : "无法生成回答。";
                    }
                    if ("length".equals(result.getFinishReason())) {
                        accumulatedAnswer.append(content);
                        emitEvent(eventConsumer, "thinking", "✍️ 回答较长，正在继续补全...");
                        messages.add(new LlmService.ChatMessage("user", "你的上一段回答因为长度限制中断了。请从中断处继续补全，不要重复已经回答的内容，直到完整回答结束。"));
                        continue;
                    }
                    if (accumulatedAnswer.length() > 0) {
                        accumulatedAnswer.append(content);
                        return ensureAnswerQuality(question, accumulatedAnswer.toString(), messages, eventConsumer);
                    }
                    return ensureAnswerQuality(question, content, messages, eventConsumer);
                }

                if (assistantMessage.getContent() != null && !assistantMessage.getContent().trim().isEmpty()) {
                    accumulatedAnswer.append(assistantMessage.getContent()).append("\n\n");
                }

                if ("length".equals(result.getFinishReason())) {
                    emitEvent(eventConsumer, "thinking", "✍️ 当前步骤内容较长，正在继续补全...");
                }

                for (LlmService.ToolCall toolCall : assistantMessage.getToolCalls()) {
                    String toolDesc = getToolDescription(toolCall.getName(), toolCall.getArguments());
                    log.info("Tool call: {}({})", toolCall.getName(), toolCall.getArguments());
                    emitEvent(eventConsumer, "tool", toolDesc);

                    String toolResult = executeTool(toolCall.getName(), toolCall.getArguments());

                    LlmService.ChatMessage toolMsg = new LlmService.ChatMessage();
                    toolMsg.setRole("tool");
                    toolMsg.setContent(toolResult);
                    toolMsg.setToolCallId(toolCall.getId());
                    messages.add(toolMsg);
                }
            }

            emitEvent(eventConsumer, "thinking", "📝 工具检索已完成，正在整理结构化回答...");
            messages.add(new LlmService.ChatMessage("user", buildFinalSummaryInstruction(question)));
            LlmService.ChatResult finalResult = continueFinalAnswer(messages, accumulatedAnswer, eventConsumer);
            String finalContent = finalResult.getMessage().getContent();
            return finalContent != null && !finalContent.trim().isEmpty()
                    ? ensureAnswerQuality(question, finalContent, messages, eventConsumer)
                    : "回答生成超时。";
        } catch (LlmService.TokenLimitExceededException e) {
            log.warn("Token limit exceeded: {}", e.getMessage());
            String tip = "## ⚠️ 问题内容超出模型最大 Token 限制\n\n"
                    + "**错误信息**：" + e.getMessage() + "\n\n"
                    + "### 解决方案\n\n"
                    + "1. **缩短问题**：尝试精简问题内容，减少不必要的细节。\n"
                    + "2. **增大最大 Token 数**：在配置页面调整当前模型的 **最大输出 Token 数（max_tokens）**。\n"
                    + "3. **切换模型**：如果当前模型上下文窗口较小，可在聊天页面切换到支持更长上下文的模型。\n";
            emitEvent(eventConsumer, "error", "问题内容超出模型最大 Token 限制，请缩短问题或增大 max_tokens 设置");
            return tip;
        } catch (Exception e) {
            log.error("LLM answer failed, falling back to local search", e);
            emitEvent(eventConsumer, "error", "大模型调用失败: " + e.getMessage());
            return "⚠️ 大模型调用失败: " + e.getMessage() + "\n\n---\n\n" + answerWithLocalSearch(question);
        }
    }

    private String buildFinalSummaryInstruction(String question) {
        return "停止继续调用工具。请基于目前已经返回的文档和代码检索结果，直接回答用户原问题：\"" + question + "\"。"
                + "要求：1）不要输出搜索关键词；2）不要只列字段名；3）如果没有找到完整逻辑，要明确说明证据不足；"
                + "4）按“结论、已查到的依据、计算流程、关键字段、边界情况、建议继续核对的位置”组织中文回答；"
                + "5）若已有代码片段或文件路径，请引用它们并解释其作用。";
    }

    private String ensureAnswerQuality(String question, String answer, List<LlmService.ChatMessage> messages, Consumer<StreamEvent> eventConsumer) {
        if (!isLowQualityAnswer(question, answer)) {
            return answer;
        }
        log.warn("Low quality answer detected, rewriting. question={}, answer={}", question, answer);
        emitEvent(eventConsumer, "thinking", "⚠️ 检测到回答质量较低，正在重新整理...");
        List<LlmService.ChatMessage> rewriteMessages = new ArrayList<>(messages);
        rewriteMessages.add(new LlmService.ChatMessage("assistant", answer));
        rewriteMessages.add(new LlmService.ChatMessage("user", "上一条回答质量不合格，像关键词堆砌。请不要再调用工具，直接基于已有上下文重写为结构化中文答案。用户原问题：" + question + "。如果证据不足，请明确写出未找到完整计算逻辑，并总结已查到的线索，不允许只输出关键词。"));
        try {
            LlmService.ChatResult rewriteResult = continueFinalAnswer(rewriteMessages, new StringBuilder(), eventConsumer);
            String rewritten = rewriteResult.getMessage().getContent();
            if (rewritten != null && !rewritten.trim().isEmpty() && !isLowQualityAnswer(question, rewritten)) {
                return rewritten;
            }
        } catch (Exception e) {
            log.warn("Rewrite low quality answer failed: {}", e.getMessage());
        }
        return buildInsufficientEvidenceAnswer(question);
    }

    private boolean isLowQualityAnswer(String question, String answer) {
        if (answer == null || answer.trim().isEmpty()) {
            return true;
        }
        String trimmed = answer.trim();
        if (trimmed.length() < 80 && isLogicQuestion(question)) {
            return true;
        }
        int chinesePunctuation = countMatches(trimmed, '，') + countMatches(trimmed, '。') + countMatches(trimmed, '；') + countMatches(trimmed, '：');
        int spaces = countMatches(trimmed, ' ');
        boolean hasStructure = trimmed.contains("##") || trimmed.contains("###") || trimmed.contains("1.") || trimmed.contains("- ") || trimmed.contains("结论") || trimmed.contains("流程") || trimmed.contains("步骤");
        if (isLogicQuestion(question) && spaces >= 4 && chinesePunctuation == 0 && !hasStructure) {
            return true;
        }
        if (trimmed.matches("^[\\p{IsHan}A-Za-z0-9_ .。-]{1,120}$") && spaces >= 5 && !hasStructure) {
            return true;
        }
        return false;
    }

    private boolean isLogicQuestion(String question) {
        if (question == null) {
            return false;
        }
        return question.contains("梳理") || question.contains("逻辑") || question.contains("计算") || question.contains("流程") || question.contains("实现") || question.contains("说明");
    }

    private int countMatches(String text, char ch) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == ch) {
                count++;
            }
        }
        return count;
    }

    private String buildInsufficientEvidenceAnswer(String question) {
        return "## 暂未找到完整可确认的业务逻辑\n\n"
                + "针对问题：" + question + "\n\n"
                + "当前检索结果不足以直接还原完整计算流程。系统没有返回可支撑结论的完整代码路径、方法入口或公式实现，因此不能把零散关键词当作答案。\n\n"
                + "### 已发现的相关线索\n\n"
                + "- 问题可能与合同、免租期、租金计算、租期周期等字段或模块相关。\n"
                + "- 需要进一步定位实际代码中的计算入口，例如包含 rentPeriod、freeRent、rentAmount、合同租赁等关键词的方法。\n\n"
                + "### 建议继续核对\n\n"
                + "1. 重新执行项目分析，确保业务项目源码已经被索引。\n"
                + "2. 在本地项目中搜索：`免租期`、`rentPeriod`、`freeRent`、`rentAmount`、`租金计算`。\n"
                + "3. 找到具体类或方法后，再基于代码梳理计算公式、边界条件和生效范围。";
    }

    private LlmService.ChatResult continueFinalAnswer(List<LlmService.ChatMessage> messages, StringBuilder prefix, Consumer<StreamEvent> eventConsumer) {
        StringBuilder fullAnswer = new StringBuilder();
        if (prefix != null && prefix.length() > 0) {
            fullAnswer.append(prefix);
        }

        for (int i = 0; i < 3; i++) {
            LlmService.ChatResult result = llmService.chat(messages, null);
            LlmService.ChatMessage message = result.getMessage();
            String content = message.getContent() != null ? message.getContent() : "";
            log.info("Final answer round {} finishReason={}, contentLength={}", i + 1, result.getFinishReason(), content.length());
            fullAnswer.append(content);
            messages.add(message);

            if (!"length".equals(result.getFinishReason())) {
                LlmService.ChatResult finalResult = new LlmService.ChatResult();
                LlmService.ChatMessage finalMessage = new LlmService.ChatMessage("assistant", fullAnswer.toString());
                finalResult.setMessage(finalMessage);
                finalResult.setFinishReason(result.getFinishReason());
                return finalResult;
            }

            emitEvent(eventConsumer, "thinking", "✍️ 回答达到输出上限，正在继续补全...");
            messages.add(new LlmService.ChatMessage("user", "继续从上一句中断处往下写，不要重复前文，不要调用工具。"));
        }

        LlmService.ChatResult finalResult = new LlmService.ChatResult();
        LlmService.ChatMessage finalMessage = new LlmService.ChatMessage("assistant", fullAnswer.toString() + "\n\n> 由于模型单次输出长度限制，回答可能仍有未展开部分。可以继续追问具体章节。" );
        finalResult.setMessage(finalMessage);
        finalResult.setFinishReason("length");
        return finalResult;
    }

    private void normalizeDsmlToolCalls(LlmService.ChatMessage assistantMessage) {
        if (assistantMessage == null || assistantMessage.getContent() == null) {
            return;
        }
        if (assistantMessage.getToolCalls() != null && !assistantMessage.getToolCalls().isEmpty()) {
            return;
        }
        List<LlmService.ToolCall> dsmlToolCalls = parseDsmlToolCalls(assistantMessage.getContent());
        if (!dsmlToolCalls.isEmpty()) {
            assistantMessage.setToolCalls(dsmlToolCalls);
            assistantMessage.setContent(null);
            log.info("Parsed {} DSML tool call(s) from assistant content", dsmlToolCalls.size());
        }
    }

    private List<LlmService.ToolCall> parseDsmlToolCalls(String content) {
        List<LlmService.ToolCall> toolCalls = new ArrayList<>();
        String normalized = normalizeDsmlMarkers(content);
        if (!normalized.contains("<DSML_tool_calls>")) {
            return toolCalls;
        }

        Pattern invokePattern = Pattern.compile("<DSML_invoke\\s+name=\\\"([^\\\"]+)\\\">([\\s\\S]*?)</DSML_invoke>");
        Matcher invokeMatcher = invokePattern.matcher(normalized);
        while (invokeMatcher.find()) {
            String toolName = invokeMatcher.group(1);
            String body = invokeMatcher.group(2);
            String arguments = parseDsmlArguments(body);
            if (arguments != null) {
                LlmService.ToolCall toolCall = new LlmService.ToolCall();
                toolCall.setId("dsml_" + UUID.randomUUID().toString().replace("-", ""));
                toolCall.setName(toolName);
                toolCall.setArguments(arguments);
                toolCalls.add(toolCall);
            }
        }
        return toolCalls;
    }

    private String normalizeDsmlMarkers(String content) {
        return content
                .replace("<｜DSML｜tool_calls>", "<DSML_tool_calls>")
                .replace("</｜DSML｜tool_calls>", "</DSML_tool_calls>")
                .replace("<｜DSML｜invoke", "<DSML_invoke")
                .replace("</｜DSML｜invoke>", "</DSML_invoke>")
                .replace("<｜DSML｜parameter", "<DSML_parameter")
                .replace("</｜DSML｜parameter>", "</DSML_parameter>");
    }

    private String parseDsmlArguments(String body) {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode argsNode = objectMapper.createObjectNode();
            Pattern parameterPattern = Pattern.compile("<DSML_parameter\\s+name=\\\"([^\\\"]+)\\\"[^>]*>([\\s\\S]*?)</DSML_parameter>");
            Matcher parameterMatcher = parameterPattern.matcher(body);
            while (parameterMatcher.find()) {
                String name = parameterMatcher.group(1);
                String value = parameterMatcher.group(2).trim();
                putDsmlArgument(argsNode, name, value);
            }
            return objectMapper.writeValueAsString(argsNode);
        } catch (Exception e) {
            log.warn("Failed to parse DSML tool arguments: {}", e.getMessage());
            return null;
        }
    }

    private void putDsmlArgument(com.fasterxml.jackson.databind.node.ObjectNode argsNode, String name, String value) {
        if (value == null) {
            argsNode.putNull(name);
            return;
        }
        String trimmed = value.trim();
        if (trimmed.matches("-?\\d+")) {
            try {
                argsNode.put(name, Integer.parseInt(trimmed));
                return;
            } catch (NumberFormatException ignored) {}
        }
        if (trimmed.matches("-?\\d+\\.\\d+")) {
            try {
                argsNode.put(name, Double.parseDouble(trimmed));
                return;
            } catch (NumberFormatException ignored) {}
        }
        if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) {
            argsNode.put(name, Boolean.parseBoolean(trimmed));
            return;
        }
        argsNode.put(name, trimmed);
    }

    private String getToolDescription(String toolName, String argumentsJson) {
        try {
            JsonNode args = objectMapper.readTree(argumentsJson);
            switch (toolName) {
                case "search_documents":
                    return "🔍 正在搜索文档: " + (args.has("query") ? args.get("query").asText() : "");
                case "read_document_chunk":
                    return "📖 正在精读文档片段: " + (args.has("document_url") ? args.get("document_url").asText() : "");
                case "search_code":
                    return "💻 正在搜索代码: " + (args.has("query") ? args.get("query").asText() : "");
                case "get_project_info":
                    return "📊 正在获取项目信息...";
                case "read_file":
                    return "📄 正在读取文件: " + (args.has("file_path") ? args.get("file_path").asText() : "");
                default:
                    return "🔧 调用工具: " + toolName;
            }
        } catch (Exception e) {
            return "🔧 调用工具: " + toolName;
        }
    }

    private String ensureDirectToolBudget(String result) {
        if (result == null) return "";
        if (result.length() <= MAX_DIRECT_TOOL_RESULT_LENGTH) return result;
        return "Tool result is too large (" + result.length() + " characters). Please narrow the query, request a smaller range, or use read_document_chunk with a specific chunk_index instead of asking for broad content.";
    }

    private String executeTool(String toolName, String argumentsJson) {
        try {
            JsonNode args = objectMapper.readTree(argumentsJson);

            switch (toolName) {
                case "search_documents":
                    return executeSearchDocuments(args);
                case "read_document_chunk":
                    return executeReadDocumentChunk(args);
                case "search_code":
                    return executeSearchCode(args);
                case "get_project_info":
                    return executeGetProjectInfo(args);
                case "read_file":
                    return executeReadFile(args);
                default:
                    return "Unknown tool: " + toolName;
            }
        } catch (Exception e) {
            log.error("Tool execution failed: {} - {}", toolName, e.getMessage());
            return "Tool execution error: " + e.getMessage();
        }
    }

    private String executeSearchDocuments(JsonNode args) {
        String query = args.has("query") ? args.get("query").asText() : "";
        int maxResults = args.has("max_results") ? args.get("max_results").asInt() : 5;

        List<IndexManager.SearchHit> hits = indexManager.search(query, maxResults);
        List<IndexManager.SearchHit> docHits = new ArrayList<>();
        for (IndexManager.SearchHit hit : hits) {
            if ("doc".equals(hit.getType())) {
                docHits.add(hit);
            }
        }

        if (docHits.isEmpty()) {
            return "No documents found for query: \"" + query + "\". The knowledge base may be empty. Please run the crawler first to index documentation.";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Found ").append(docHits.size()).append(" candidate document chunk(s) for query \"").append(query).append("\". ");
        sb.append("These are snippets only. For accurate answers, call read_document_chunk using document_url and chunk_index.\n\n");

        for (int i = 0; i < docHits.size(); i++) {
            IndexManager.SearchHit hit = docHits.get(i);
            String content = hit.getContent() != null ? hit.getContent() : "";
            List<DocumentChunk> chunks = splitDocument(content);
            int bestChunkIndex = findBestChunkIndex(chunks, query);
            DocumentChunk chunk = chunks.isEmpty() ? new DocumentChunk(0, 0, "") : chunks.get(bestChunkIndex);

            sb.append("### Candidate ").append(i + 1).append("\n");
            sb.append("- Title: ").append(hit.getTitle()).append("\n");
            sb.append("- document_url: ").append(hit.getUrl()).append("\n");
            sb.append("- URL: ").append(hit.getUrl()).append("\n");
            sb.append("- Type: ").append(hit.getType()).append("\n");
            if (hit.getComponentName() != null && !hit.getComponentName().isEmpty()) {
                sb.append("- Component: ").append(hit.getComponentName()).append("\n");
            }
            sb.append("- Relevance Score: ").append(String.format("%.2f", hit.getScore())).append("\n");
            sb.append("- chunk_index: ").append(bestChunkIndex).append("\n");
            sb.append("- chunk_count: ").append(chunks.size()).append("\n");
            sb.append("- chunk_char_range: ").append(chunk.getStart()).append("-").append(chunk.getEnd()).append("\n");
            sb.append("- snippet:\n").append(buildRelevantSnippet(chunk.getText(), query)).append("\n\n---\n\n");
        }

        return sb.toString();
    }

    private String executeReadDocumentChunk(JsonNode args) {
        String documentUrl = args.has("document_url") ? args.get("document_url").asText() : "";
        int chunkIndex = args.has("chunk_index") ? args.get("chunk_index").asInt() : 0;
        int window = args.has("window") ? args.get("window").asInt() : 1;

        if (documentUrl == null || documentUrl.trim().isEmpty()) {
            return "Error: document_url is required. Use the document_url returned by search_documents.";
        }
        if (window < 0) window = 0;
        if (window > 2) window = 2;

        IndexManager.SearchHit hit = indexManager.findByUrl(documentUrl);
        if (hit == null || !"doc".equals(hit.getType())) {
            return "Error: Document not found for document_url: " + documentUrl + ". Run search_documents again and use an exact document_url value from the result.";
        }

        List<DocumentChunk> chunks = splitDocument(hit.getContent() != null ? hit.getContent() : "");
        if (chunks.isEmpty()) {
            return "Document is empty: " + documentUrl;
        }
        if (chunkIndex < 0 || chunkIndex >= chunks.size()) {
            return "Error: chunk_index out of range. Valid range is 0-" + (chunks.size() - 1) + ".";
        }

        int from = Math.max(0, chunkIndex - window);
        int to = Math.min(chunks.size() - 1, chunkIndex + window);

        StringBuilder sb = new StringBuilder();
        sb.append("Document: ").append(hit.getTitle()).append("\n");
        sb.append("URL: ").append(hit.getUrl()).append("\n");
        sb.append("chunk_count: ").append(chunks.size()).append("\n");
        sb.append("showing_chunks: ").append(from).append("-").append(to).append("\n\n");

        for (int i = from; i <= to; i++) {
            DocumentChunk chunk = chunks.get(i);
            sb.append("## Chunk ").append(i).append(" / ").append(chunks.size() - 1).append("\n");
            sb.append("char_range: ").append(chunk.getStart()).append("-").append(chunk.getEnd()).append("\n\n");
            sb.append(chunk.getText()).append("\n\n---\n\n");
        }

        return ensureDirectToolBudget(sb.toString());
    }

    private List<DocumentChunk> splitDocument(String content) {
        List<DocumentChunk> chunks = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return chunks;
        }
        int step = Math.max(1, DOC_CHUNK_SIZE - DOC_CHUNK_OVERLAP);
        int start = 0;
        while (start < content.length()) {
            int end = Math.min(content.length(), start + DOC_CHUNK_SIZE);
            int adjustedEnd = adjustChunkEnd(content, start, end);
            chunks.add(new DocumentChunk(start, adjustedEnd, content.substring(start, adjustedEnd)));
            if (adjustedEnd >= content.length()) {
                break;
            }
            int nextStart = adjustedEnd - DOC_CHUNK_OVERLAP;
            if (nextStart <= start) {
                nextStart = start + step;
            }
            start = nextStart;
        }
        return chunks;
    }

    private int adjustChunkEnd(String content, int start, int end) {
        if (end >= content.length()) {
            return content.length();
        }
        int paragraphBreak = content.lastIndexOf("\n\n", end);
        if (paragraphBreak > start + DOC_CHUNK_SIZE / 2) {
            return paragraphBreak + 2;
        }
        int lineBreak = content.lastIndexOf('\n', end);
        if (lineBreak > start + DOC_CHUNK_SIZE / 2) {
            return lineBreak + 1;
        }
        return end;
    }

    private int findBestChunkIndex(List<DocumentChunk> chunks, String query) {
        if (chunks.isEmpty()) {
            return 0;
        }
        String[] terms = splitQueryTerms(query);
        int bestIndex = 0;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < chunks.size(); i++) {
            String text = chunks.get(i).getText().toLowerCase();
            int score = 0;
            for (String term : terms) {
                if (!term.isEmpty()) {
                    score += countOccurrences(text, term.toLowerCase()) * Math.max(2, term.length());
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestIndex = i;
            }
        }
        return bestIndex;
    }

    private String buildRelevantSnippet(String text, String query) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String lower = text.toLowerCase();
        int pos = -1;
        for (String term : splitQueryTerms(query)) {
            if (!term.isEmpty()) {
                pos = lower.indexOf(term.toLowerCase());
                if (pos >= 0) {
                    break;
                }
            }
        }
        if (pos < 0) {
            pos = 0;
        }
        int start = Math.max(0, pos - 600);
        int end = Math.min(text.length(), pos + 1400);
        String snippet = text.substring(start, end).trim();
        if (start > 0) {
            snippet = "..." + snippet;
        }
        if (end < text.length()) {
            snippet = snippet + "...";
        }
        return snippet;
    }

    private String[] splitQueryTerms(String query) {
        if (query == null) {
            return new String[0];
        }
        return query.trim().split("[\\s,，。；;：:()（）\\[\\]{}]+");
    }

    private int countOccurrences(String text, String term) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(term, index)) >= 0) {
            count++;
            index += term.length();
        }
        return count;
    }

    private static class DocumentChunk {
        private final int start;
        private final int end;
        private final String text;

        DocumentChunk(int start, int end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }

        public int getStart() { return start; }
        public int getEnd() { return end; }
        public String getText() { return text; }
    }

    private String executeSearchCode(JsonNode args) {
        String query = args.has("query") ? args.get("query").asText() : "";
        int maxResults = args.has("max_results") ? args.get("max_results").asInt() : 5;

        List<IndexManager.SearchHit> hits = indexManager.search(query + " code", maxResults);
        List<IndexManager.SearchHit> codeHits = new ArrayList<>();
        for (IndexManager.SearchHit hit : hits) {
            if ("code_snippet".equals(hit.getType()) || "code_method".equals(hit.getType()) || "code_class".equals(hit.getType())) {
                codeHits.add(hit);
            }
        }

        if (codeHits.isEmpty()) {
            hits = indexManager.search(query, maxResults);
            for (IndexManager.SearchHit hit : hits) {
                if ("code_snippet".equals(hit.getType()) || "code_method".equals(hit.getType()) || "code_class".equals(hit.getType())) {
                    codeHits.add(hit);
                }
            }
        }

        if (codeHits.isEmpty()) {
            return "No code snippets found for query: \"" + query + "\". Please run project analysis first.";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Found ").append(codeHits.size()).append(" code snippet(s) for \"").append(query).append("\":\n\n");

        for (int i = 0; i < codeHits.size(); i++) {
            IndexManager.SearchHit hit = codeHits.get(i);
            sb.append("### Code Result ").append(i + 1).append("\n");
            sb.append("- Type: ").append(hit.getType()).append("\n");
            sb.append("- Kind: ").append(hit.getKind() != null ? hit.getKind() : "").append("\n");
            sb.append("- Component: ").append(hit.getComponentName()).append("\n");
            if (hit.getPackageName() != null && !hit.getPackageName().isEmpty()) {
                sb.append("- Package: ").append(hit.getPackageName()).append("\n");
            }
            if (hit.getClassName() != null && !hit.getClassName().isEmpty()) {
                sb.append("- Class: ").append(hit.getClassName()).append("\n");
            }
            if (hit.getMethodName() != null && !hit.getMethodName().isEmpty()) {
                sb.append("- Method: ").append(hit.getMethodName()).append("\n");
            }
            sb.append("- File: ").append(hit.getUrl()).append("\n");
            if (hit.getStartLine() > 0) {
                sb.append("- Lines: ").append(hit.getStartLine()).append("-").append(hit.getEndLine()).append("\n");
            }
            if (hit.getSummary() != null && !hit.getSummary().isEmpty()) {
                sb.append("- Summary: ").append(hit.getSummary()).append("\n");
            }
            sb.append("\n");

            sb.append("```java\n").append(hit.getContent() != null ? hit.getContent() : "").append("\n```\n\n---\n\n");
        }

        return sb.toString();
    }

    private String executeGetProjectInfo(JsonNode args) {
        String infoType = args.has("info_type") ? args.get("info_type").asText() : "all";

        AnalysisService.ProjectAnalysisResult projectResult = analysisService.getLastResult();
        if (projectResult == null) {
            return "No project analysis data available. Please run project analysis first.";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Project: ").append(projectResult.getProjectName()).append("\n");
        sb.append("Build Tool: ").append(projectResult.getBuildTool()).append("\n\n");

        if ("all".equals(infoType) || "dependencies".equals(infoType)) {
            sb.append("## Dependencies\n");
            List<String> deps = projectResult.getDependencies();
            if (deps != null && !deps.isEmpty()) {
                for (String dep : deps) {
                    sb.append("- ").append(dep).append("\n");
                }
            } else {
                sb.append("No dependencies found.\n");
            }
            sb.append("\n");
        }

        if ("all".equals(infoType) || "components".equals(infoType)) {
            sb.append("## Components\n");
            List<Map<String, Object>> components = projectResult.getComponents();
            if (components != null && !components.isEmpty()) {
                for (Map<String, Object> comp : components) {
                    sb.append("- **").append(comp.get("type")).append("**: ").append(comp.get("className"));
                    if (comp.get("filePath") != null) {
                        sb.append(" (").append(comp.get("filePath")).append(")");
                    }
                    sb.append("\n");
                }
            } else {
                sb.append("No components found.\n");
            }
            sb.append("\n");
        }

        if ("all".equals(infoType) || "architecture".equals(infoType)) {
            sb.append("## Used Third-Party Components\n");
            List<String> used = projectResult.getUsedComponents();
            if (used != null && !used.isEmpty()) {
                for (String u : used) {
                    sb.append("- ").append(u).append("\n");
                }
            } else {
                sb.append("No third-party component usage detected.\n");
            }
        }

        return sb.toString();
    }

    private String executeReadFile(JsonNode args) {
        String filePath = args.has("file_path") ? args.get("file_path").asText() : "";
        int startLine = args.has("start_line") ? args.get("start_line").asInt() : 1;
        int endLine = args.has("end_line") ? args.get("end_line").asInt() : 0;

        if (filePath == null || filePath.trim().isEmpty()) {
            return "Error: file_path is required.";
        }

        try {
            java.nio.file.Path path = java.nio.file.Paths.get(filePath);
            if (!java.nio.file.Files.exists(path)) {
                String rootPath = agentProperties.getLocalProject().getRootPath();
                if (rootPath != null && !rootPath.isEmpty()) {
                    path = java.nio.file.Paths.get(rootPath, filePath);
                }
            }

            if (!java.nio.file.Files.exists(path)) {
                return "Error: File not found: " + filePath + ". Please check the file path from search_code results.";
            }

            java.util.List<String> allLines = java.nio.file.Files.readAllLines(path, java.nio.charset.StandardCharsets.UTF_8);
            int totalLines = allLines.size();

            if (startLine < 1) startLine = 1;
            if (endLine <= 0 || endLine > totalLines) endLine = totalLines;
            if (startLine > totalLines) startLine = totalLines;

            StringBuilder sb = new StringBuilder();
            sb.append("File: ").append(path.toAbsolutePath()).append("\n");
            sb.append("Total lines: ").append(totalLines);
            if (startLine > 1 || endLine < totalLines) {
                sb.append(" (showing lines ").append(startLine).append("-").append(endLine).append(")");
            }
            sb.append("\n\n");

            for (int i = startLine - 1; i < endLine && i < allLines.size(); i++) {
                sb.append(String.format("%4d", i + 1)).append(" → ").append(allLines.get(i)).append("\n");
            }

            if (endLine < totalLines) {
                sb.append("\n... (").append(totalLines - endLine).append(" more lines below. Use start_line/end_line to read more.)");
            }

            return sb.toString();
        } catch (Exception e) {
            log.error("Failed to read file: {}", filePath, e);
            return "Error reading file: " + e.getMessage();
        }
    }

    private String answerWithLocalSearch(String question) {
        if (isLogicQuestion(question)) {
            return answerLogicQuestionWithLocalSearch(question);
        }

        String componentName = keywordMatcher.extractComponentName(question);
        log.info("Extracted component name: {}", componentName);

        StringBuilder answer = new StringBuilder();
        answer.append("## ").append(componentName).append("\n\n");

        List<IndexManager.SearchHit> docHits = indexManager.search(componentName, 5);
        appendDocumentationSection(answer, docHits, componentName);

        AnalysisService.ProjectAnalysisResult projectResult = analysisService.getLastResult();
        appendDependencySection(answer, projectResult, componentName);
        appendCodeSnippetSection(answer, projectResult, componentName);

        List<IndexManager.SearchHit> codeHits = indexManager.search(componentName + " code", 3);
        appendIndexedCodeSnippets(answer, codeHits);

        if (docHits.isEmpty() && (projectResult == null || projectResult.getUsedComponents() == null
                || !projectResult.getUsedComponents().contains(componentName))) {
            answer.append("\n---\n\n> ⚠️ 未找到与 **").append(componentName).append("** 相关的文档或代码。");
            answer.append("请先执行爬取和项目分析以建立知识库。\n");
        }

        answer.append("\n\n> 💡 **提示**: 启用大模型(LLM)配置后，可以获得更智能的回答。");

        return answer.toString();
    }

    private String answerLogicQuestionWithLocalSearch(String question) {
        List<IndexManager.SearchHit> hits = indexManager.search(question, 8);
        StringBuilder answer = new StringBuilder();
        answer.append("## 本地检索结果不足以直接梳理完整逻辑\n\n");
        answer.append("你问的是：").append(question).append("\n\n");
        answer.append("当前处于本地检索模式，系统只能返回命中的文档/代码片段，不能像大模型一样可靠地归纳完整业务计算流程。为避免再次出现关键词堆砌，下面只给出可核对线索。\n\n");

        boolean found = false;
        for (IndexManager.SearchHit hit : hits) {
            if (!"code_snippet".equals(hit.getType()) && !"doc".equals(hit.getType())) {
                continue;
            }
            if (!found) {
                answer.append("### 已命中的线索\n\n");
                found = true;
            }
            answer.append("- **类型**：").append(hit.getType()).append("\n");
            answer.append("  **来源**：").append(hit.getUrl()).append("\n");
            if (hit.getComponentName() != null && !hit.getComponentName().isEmpty()) {
                answer.append("  **组件/关键词**：").append(hit.getComponentName()).append("\n");
            }
            String snippet = buildRelevantSnippet(hit.getContent(), question);
            if (snippet.length() > 500) {
                snippet = snippet.substring(0, 500) + "...";
            }
            answer.append("  **片段**：").append(snippet.replace("\n", " ")).append("\n\n");
        }

        if (!found) {
            answer.append("### 未找到有效线索\n\n");
            answer.append("没有检索到能支撑“计算逻辑梳理”的代码或文档片段。\n\n");
        }

        answer.append("### 建议\n\n");
        answer.append("1. 启用大模型模式后重新提问，可自动汇总多个代码片段。\n");
        answer.append("2. 确认业务项目源码路径配置正确，并重新执行“开始分析”。\n");
        answer.append("3. 如果知道具体类名、方法名或字段名，可以带上它们再次提问。\n");
        return answer.toString();
    }

    private void appendDocumentationSection(StringBuilder answer, List<IndexManager.SearchHit> hits, String componentName) {
        boolean found = false;
        for (IndexManager.SearchHit hit : hits) {
            if ("doc".equals(hit.getType())) {
                if (!found) {
                    answer.append("### 📖 官方文档说明\n\n");
                    found = true;
                }
                String content = hit.getContent();
                String firstParagraph = extractFirstParagraph(content);
                String firstCodeBlock = extractFirstCodeBlock(content);
                answer.append("**来源**: [").append(hit.getTitle()).append("](").append(hit.getUrl()).append(")\n\n");
                if (!firstParagraph.isEmpty()) {
                    answer.append(firstParagraph).append("\n\n");
                }
                if (!firstCodeBlock.isEmpty()) {
                    answer.append(firstCodeBlock).append("\n\n");
                }
                answer.append("---\n\n");
            }
        }
    }

    private void appendDependencySection(StringBuilder answer, AnalysisService.ProjectAnalysisResult projectResult, String componentName) {
        if (projectResult == null || projectResult.getDependencies() == null) return;
        String lowerComponent = componentName.toLowerCase();
        for (String dep : projectResult.getDependencies()) {
            if (dep.toLowerCase().contains(lowerComponent)) {
                answer.append("### 📦 依赖配置\n\n");
                answer.append("当前项目已声明以下相关依赖：\n\n");
                String buildTool = projectResult.getBuildTool();
                if ("maven".equals(buildTool)) {
                    answer.append("```xml\n<dependency>\n");
                    String[] parts = dep.split(":");
                    if (parts.length >= 2) {
                        answer.append("    <groupId>").append(parts[0]).append("</groupId>\n");
                        answer.append("    <artifactId>").append(parts[1]).append("</artifactId>\n");
                        if (parts.length >= 3) {
                            answer.append("    <version>").append(parts[2]).append("</version>\n");
                        }
                    }
                    answer.append("</dependency>\n```\n\n");
                } else if ("gradle".equals(buildTool)) {
                    answer.append("```groovy\nimplementation '").append(dep).append("'\n```\n\n");
                } else {
                    answer.append("`").append(dep).append("`\n\n");
                }
                return;
            }
        }
    }

    private void appendCodeSnippetSection(StringBuilder answer, AnalysisService.ProjectAnalysisResult projectResult, String componentName) {
        if (projectResult == null || projectResult.getCodeSnippets() == null) return;
        boolean found = false;
        for (Map<String, String> snippet : projectResult.getCodeSnippets()) {
            if (componentName.equals(snippet.get("component"))) {
                if (!found) {
                    answer.append("### 💻 本地项目代码实例\n\n");
                    found = true;
                }
                answer.append("**文件**: `").append(snippet.get("file")).append("`");
                if (snippet.get("className") != null) {
                    answer.append(" (类: `").append(snippet.get("className")).append("`)");
                }
                answer.append("\n\n");
                answer.append("```java\n").append(snippet.get("code")).append("\n```\n\n");
            }
        }
    }

    private void appendIndexedCodeSnippets(StringBuilder answer, List<IndexManager.SearchHit> hits) {
        boolean found = false;
        for (IndexManager.SearchHit hit : hits) {
            if ("code_snippet".equals(hit.getType())) {
                if (!found) {
                    answer.append("### 🔍 索引中的代码片段\n\n");
                    found = true;
                }
                answer.append("**组件**: `").append(hit.getComponentName()).append("` | **文件**: `").append(hit.getUrl()).append("`\n\n");
                answer.append("```java\n").append(hit.getContent() != null ? hit.getContent() : "").append("\n```\n\n");
            }
        }
    }

    private String extractFirstParagraph(String content) {
        if (content == null || content.isEmpty()) return "";
        String[] lines = content.split("\n");
        StringBuilder paragraph = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                if (paragraph.length() > 0) break;
                continue;
            }
            if (trimmed.startsWith("#") || trimmed.startsWith("```") || trimmed.startsWith("|")) continue;
            paragraph.append(trimmed).append(" ");
            if (paragraph.length() > 300) break;
        }
        return paragraph.toString().trim();
    }

    private String extractFirstCodeBlock(String content) {
        if (content == null || content.isEmpty()) return "";
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("```[\\s\\S]*?```", java.util.regex.Pattern.MULTILINE).matcher(content);
        if (matcher.find()) {
            return matcher.group();
        }
        return "";
    }
}
