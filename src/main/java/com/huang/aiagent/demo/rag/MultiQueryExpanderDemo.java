package com.huang.aiagent.demo.rag;

import jakarta.annotation.Resource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;


import java.util.List;

/**
 * @Author huang
 **/


/**
 *多扩展查询
 */

public class MultiQueryExpanderDemo {

    @Resource
    private ChatClient.Builder chatClientBuilder;

public List<Query> expand(String query) {
    MultiQueryExpander queryExpander = MultiQueryExpander.builder()
            .chatClientBuilder(chatClientBuilder)
            .numberOfQueries(3)
            .build();
    List<Query> queries = queryExpander.expand(new Query("你是谁"));
    return queries;
    }
}
