package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiSharedSessionLeaseTest {
    @Test void rejectedSynchronousRequestCannotPersistUserMessage() throws Exception {
        var ctor=AiChatService.class.getConstructors()[0];Object[] args=new Object[ctor.getParameterCount()];
        com.easyshell.server.ai.repository.AiChatSessionRepository sessions=null;
        com.easyshell.server.ai.repository.AiChatMessageRepository messages=null;
        for(int i=0;i<args.length;i++) {
            args[i]=mock(ctor.getParameterTypes()[i]);
            if(args[i] instanceof com.easyshell.server.ai.repository.AiChatSessionRepository value) sessions=value;
            if(args[i] instanceof com.easyshell.server.ai.repository.AiChatMessageRepository value) messages=value;
        }
        var service=(AiChatService)ctor.newInstance(args);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"liteUsers",mock(com.easyshell.server.security.LiteUserAccess.class));
        var session=new com.easyshell.server.ai.model.entity.AiChatSession();session.setId("s");session.setUserId(1L);
        when(sessions.findById("s")).thenReturn(java.util.Optional.of(session));
        var method=AiChatService.class.getDeclaredMethod("withSessionActor",String.class,Long.class,Supplier.class);method.setAccessible(true);
        @SuppressWarnings("unchecked") Flux<String> owner=(Flux<String>)method.invoke(service,"s",1L,(Supplier<Flux<String>>)Flux::never);
        var subscription=owner.subscribe();
        try {
            var request=new com.easyshell.server.ai.model.dto.AiChatRequest();request.setSessionId("s");request.setMessage("must-not-save");
            assertThrows(com.easyshell.server.common.exception.BusinessException.class,()->service.chat(request,2L,null));
            verifyNoInteractions(messages);
        } finally {subscription.dispose();}
    }
    @Test void crossActorConcurrentSubscriptionFailsAndCancelReleasesOnlyItsLease() throws Exception {
        var ctor=AiChatService.class.getConstructors()[0];Object[] args=new Object[ctor.getParameterCount()];
        for(int i=0;i<args.length;i++) args[i]=mock(ctor.getParameterTypes()[i]);
        var service=(AiChatService)ctor.newInstance(args);
        var method=AiChatService.class.getDeclaredMethod("withSessionActor",String.class,Long.class,Supplier.class);method.setAccessible(true);
        @SuppressWarnings("unchecked") Flux<String> first=(Flux<String>)method.invoke(service,"s",1L,(Supplier<Flux<String>>)Flux::never);
        @SuppressWarnings("unchecked") Flux<String> second=(Flux<String>)method.invoke(service,"s",2L,(Supplier<Flux<String>>)Flux::never);
        var active=first.subscribe();var error=new AtomicReference<Throwable>();second.subscribe(value->{},error::set);
        assertInstanceOf(com.easyshell.server.common.exception.BusinessException.class,error.get());
        // A rejected subscriber must not release A's lease.
        error.set(null);second.subscribe(value->{},error::set);assertNotNull(error.get());
        active.dispose();
        error.set(null);var current=second.subscribe(value->{},error::set);assertNull(error.get());current.dispose();
        var again=first.subscribe(value->{},error::set);assertNull(error.get());again.dispose();
    }
}
