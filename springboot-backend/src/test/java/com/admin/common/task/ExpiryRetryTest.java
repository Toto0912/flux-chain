package com.admin.common.task;

import com.admin.entity.User;
import com.admin.service.QuotaPauseService;
import com.admin.service.UserService;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;

class ExpiryRetryTest {
    @Test void oneDeadlockRetriesOnceAndOtherOwnersStillRun() {
        var task=new ResetFlowAsync();
        var users=mock(UserService.class);
        var quota=mock(QuotaPauseService.class);
        ReflectionTestUtils.setField(task,"userService",users);
        ReflectionTestUtils.setField(task,"quotaPause",quota);
        var a=new User();a.setId(1L);
        var b=new User();b.setId(2L);
        var c=new User();c.setId(3L);
        when(users.list(any())).thenReturn(List.of(a,b,c));
        var deadlock=new RuntimeException(new SQLException("fixture","40001",1213));
        doThrow(deadlock).doNothing().when(quota).expireUser(eq(1L),anyLong());
        doThrow(new IllegalStateException("fixture")).when(quota).expireUser(eq(2L),anyLong());
        task.user();
        verify(quota,times(2)).expireUser(eq(1L),anyLong());
        verify(quota).expireUser(eq(2L),anyLong());
        verify(quota).expireUser(eq(3L),anyLong());
    }
}
