package fi.haagahelia.accounting.web;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.Instant;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.*;

public class SessionGuard extends OncePerRequestFilter {
    private final AuthLimits limits;
    private final UserRepository users;
    private final MobileRefreshTokenService tokens;
    public SessionGuard(AuthLimits l,UserRepository u,MobileRefreshTokenService t){limits=l;users=u;tokens=t;}
    public static void limited(HttpServletResponse response,int seconds) throws IOException {
        response.setStatus(429);
        response.setHeader("Retry-After",Integer.toString(seconds));
        response.setContentType("application/json");
        response.getWriter().write("{\"message\":\"LOGIN_LIMIT\",\"retryAfter\":"+seconds+"}");
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException, IOException {
        String path=request.getRequestURI().substring(request.getContextPath().length());
        if(request.getMethod().equals("POST") && (path.equals("/api/auth/login")||path.equals("/login"))) {
            String name=java.util.Objects.toString(request.getParameter("username"),"").trim();
            int wait=Math.max(limits.attempt("ip:"+request.getRemoteAddr(),false),limits.attempt("user:"+name,false));
            if(wait>0){ limited(response,wait);return; }
        }
        var session=request.getSession(false);
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if(auth!=null && session!=null && session.getAttribute("revision") instanceof Long revision) {
            var user=users.findByUsername(auth.getName());
            var mobile=(String)session.getAttribute("mobile");
            if(user==null || user.getSecurityVersion()!=revision ||
                    (session.getAttribute("appleLoginMs") instanceof Long since && since<=user.getAppleRevokedAtMs()) ||
                    mobile!=null && !tokens.active(mobile,user.getId(),Instant.now())) {
                session.invalidate();
                SecurityContextHolder.clearContext();
            }
        }
        chain.doFilter(request,response);
    }
}
