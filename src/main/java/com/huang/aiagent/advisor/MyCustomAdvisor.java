//package com.huang.aiagent.app;
//
//import org.springframework.ai.chat.client.advisor.api.*;
//import reactor.core.publisher.Flux;
//
//public class MyCustomAdvisor implements CallAroundAdvisor, StreamAroundAdvisor {
//    @Override
//    public AdvisedResponse aroundCall(AdvisedRequest advisedRequest, CallAroundAdvisorChain chain) {
//
//            // 1. 处理请求（前置处理）
//            AdvisedRequest modifiedRequest = processRequest(advisedRequest);
//
//            // 2. 调用链中的下一个Advisor
//            AdvisedResponse response = chain.nextAroundCall(modifiedRequest);
//
//            // 3. 处理响应（后置处理）
//            return processResponse(response);
//
//    }
//
//    @Override
//    public Flux<AdvisedResponse> aroundStream(AdvisedRequest advisedRequest, StreamAroundAdvisorChain chain) {
//            // 1. 处理请求
//            AdvisedRequest modifiedRequest = processRequest(advisedRequest);
//
//            // 2. 调用链中的下一个Advisor并处理流式响应
//            return chain.nextAroundStream(modifiedRequest)
//                    .map(response -> processResponse(response));
//
//
//    }
//
//    @Override
//    public String getName() {
//        return "huang的自定义Advisor";
//    }
//
//    @Override
//    public int getOrder() {
//        return 100;
//    }
//    // 实现方法...
//}
