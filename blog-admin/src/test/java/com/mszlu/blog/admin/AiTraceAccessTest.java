package com.mszlu.blog.admin;

import com.mszlu.blog.admin.config.SecurityConfig;
import com.mszlu.blog.admin.controller.AiTraceAdminController;
import com.mszlu.blog.admin.service.AdminService;
import com.mszlu.blog.admin.service.AiTraceAdminService;
import com.mszlu.blog.admin.service.AuthService;
import com.mszlu.blog.admin.service.SecurityUserService;
import com.mszlu.blog.admin.vo.Admin;
import com.mszlu.blog.admin.vo.Result;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringJUnitWebConfig
class AiTraceAccessTest {
    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, AuthService.class, SecurityUserService.class, AiTraceAdminController.class})
    static class Config {
        @MockBean
        AdminService admins;

        @MockBean
        AiTraceAdminService traces;
    }

    @Test
    void onlySuperAdminCanReadTraces(@Autowired WebApplicationContext context,
                                     @Autowired AdminService admins, @Autowired AiTraceAdminService traces) throws Exception {
        var mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
        when(traces.page(any())).thenReturn(Result.success("private-marker"));
        when(traces.detail("42")).thenReturn(Result.success("private-marker"));
        when(traces.scenes()).thenReturn(Result.success("private-marker"));
        for (int role = 0; role <= 2; role++) {
            var admin = new Admin();
            admin.setId((long) role);
            admin.setUsername("user" + role);
            admin.setPassword(new BCryptPasswordEncoder(4).encode("sample"));
            when(admins.findAdminByUsername(admin.getUsername())).thenReturn(admin);
            for (String path : new String[]{"page", "42", "scenes"}) {
                String url = "/admin/ai/trace/" + path;
                var request = path.equals("page") ? post(url).contentType("application/json").content("{}") : get(url);
                if (role != 0) {
                    String value = admin.getUsername() + ":sample";
                    request.header("Authorization", "Basic " + Base64.getEncoder()
                            .encodeToString(value.getBytes(StandardCharsets.UTF_8)));
                }
                var response = mvc.perform(request.accept("application/json"));
                if (role == 1) {
                    response.andExpect(status().isOk()).andExpect(content().string(containsString("private-marker")));
                } else {
                    response.andExpect(status().is(role == 0 ? 401 : 403))
                            .andExpect(content().string(not(containsString("private-marker"))));
                }
            }
        }
        verify(admins, never()).findPermissionByAdminId(anyLong());
        verify(traces).detail("42");
        verify(traces).page(any());
    }
}
