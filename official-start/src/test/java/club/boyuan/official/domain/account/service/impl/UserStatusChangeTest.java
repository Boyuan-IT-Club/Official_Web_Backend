package club.boyuan.official.domain.account.service.impl;

import club.boyuan.official.common.exception.BusinessException;
import club.boyuan.official.persistence.entity.User;
import club.boyuan.official.persistence.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserStatusChangeTest {
    @Mock UserMapper users;
    @InjectMocks UserServiceImpl service;

    private void signIn(Integer signedId) {
        var auth = new UsernamePasswordAuthenticationToken("operator", null, List.of());
        auth.setDetails(signedId);
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void refusesSingleAndMixedBatchSelfFreezeBeforeAnyWrite() {
        signIn(7);
        assertEquals("不能冻结自己的账号", assertThrows(BusinessException.class,
                () -> service.updateUserStatus(7, "frozen")).getMessage());
        assertEquals("不能冻结自己的账号", assertThrows(BusinessException.class,
                () -> service.batchUpdateUserStatus(List.of(19, 7), "frozen")).getMessage());
        verifyNoInteractions(users);
    }

    @Test
    void legacyTokenResolvesOperatorBeforeFreezing() {
        signIn(null);
        User actor = new User();
        actor.setUserId(7);
        when(users.selectByUsername("operator")).thenReturn(actor);
        assertThrows(BusinessException.class, () -> service.updateUserStatus(7, "frozen"));
        verify(users, never()).batchUpdateStatusByIds(anyList(), anyBoolean());
    }

    @Test
    void freezesAndUnfreezesAnotherAccount() {
        signIn(7);
        User target = new User();
        target.setUserId(19);
        when(users.selectById(19)).thenReturn(target);
        when(users.batchUpdateStatusByIds(List.of(19), false)).thenReturn(1);
        when(users.batchUpdateStatusByIds(List.of(19), true)).thenReturn(1);
        assertEquals(0, service.updateUserStatus(19, "frozen").getStatus());
        assertEquals(1, service.updateUserStatus(19, "active").getStatus());
    }
}
