package com.tech.agent.qa;

import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class ComponentKeywordMatcher {
    private static final Map<String, String> KEYWORD_MAP = new LinkedHashMap<>();

    static {
        KEYWORD_MAP.put("resttemplate", "RestTemplate");
        KEYWORD_MAP.put("rest template", "RestTemplate");
        KEYWORD_MAP.put("webclient", "WebClient");
        KEYWORD_MAP.put("web client", "WebClient");
        KEYWORD_MAP.put("feign", "FeignClient");
        KEYWORD_MAP.put("feignclient", "FeignClient");
        KEYWORD_MAP.put("jdbctemplate", "JdbcTemplate");
        KEYWORD_MAP.put("jdbc template", "JdbcTemplate");
        KEYWORD_MAP.put("jpa", "JPA");
        KEYWORD_MAP.put("entitymanager", "EntityManager");
        KEYWORD_MAP.put("entity manager", "EntityManager");
        KEYWORD_MAP.put("redistemplate", "RedisTemplate");
        KEYWORD_MAP.put("redis template", "RedisTemplate");
        KEYWORD_MAP.put("redis", "RedisTemplate");
        KEYWORD_MAP.put("rabbittemplate", "RabbitTemplate");
        KEYWORD_MAP.put("rabbit", "RabbitTemplate");
        KEYWORD_MAP.put("rabbitmq", "RabbitTemplate");
        KEYWORD_MAP.put("kafka", "KafkaTemplate");
        KEYWORD_MAP.put("kafkatemplate", "KafkaTemplate");
        KEYWORD_MAP.put("mongotemplate", "MongoTemplate");
        KEYWORD_MAP.put("mongo", "MongoTemplate");
        KEYWORD_MAP.put("mongodb", "MongoTemplate");
        KEYWORD_MAP.put("elasticsearch", "ElasticsearchRestTemplate");
        KEYWORD_MAP.put("objectmapper", "ObjectMapper");
        KEYWORD_MAP.put("object mapper", "ObjectMapper");
        KEYWORD_MAP.put("jackson", "ObjectMapper");
        KEYWORD_MAP.put("spring boot", "SpringBoot");
        KEYWORD_MAP.put("springboot", "SpringBoot");
        KEYWORD_MAP.put("springmvc", "SpringMVC");
        KEYWORD_MAP.put("spring mvc", "SpringMVC");
        KEYWORD_MAP.put("controller", "RestController");
        KEYWORD_MAP.put("restcontroller", "RestController");
        KEYWORD_MAP.put("service", "Service");
        KEYWORD_MAP.put("repository", "Repository");
        KEYWORD_MAP.put("configuration", "Configuration");
        KEYWORD_MAP.put("bean", "Bean");
        KEYWORD_MAP.put("autowired", "Autowired");
        KEYWORD_MAP.put("requestmapping", "RequestMapping");
        KEYWORD_MAP.put("getmapping", "GetMapping");
        KEYWORD_MAP.put("postmapping", "PostMapping");
    }

    public String extractComponentName(String question) {
        if (question == null || question.trim().isEmpty()) {
            return "";
        }

        String lowerQuestion = question.toLowerCase();

        for (Map.Entry<String, String> entry : KEYWORD_MAP.entrySet()) {
            if (lowerQuestion.contains(entry.getKey())) {
                return entry.getValue();
            }
        }

        String[] words = question.split("\\s+");
        for (String word : words) {
            if (word.length() > 2 && Character.isUpperCase(word.charAt(0))) {
                return word;
            }
        }

        return question.trim();
    }
}
