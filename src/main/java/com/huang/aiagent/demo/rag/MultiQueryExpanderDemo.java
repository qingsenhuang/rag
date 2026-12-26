package com.huang.aiagent.demo.rag;

import jakarta.annotation.Resource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;

import javax.management.Query;
import java.util.List;

/**
 * @Author huang
 **/

public class MultiQueryExpanderDemo {

    @Resource
    private ChatClient.Builder chatClientBuilder;

public List<Query> expand(Query query) {
    MultiQueryExpander queryExpander = MultiQueryExpander.builder()
            .chatClientBuilder(chatClientBuilder)
            .numberOfQueries(3)
            .build();
    List<Query> queries = queryExpander.expand(query);
    return queries;
    }
}
