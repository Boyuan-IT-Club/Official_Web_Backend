package club.boyuan.official.web.security;

import jakarta.servlet.http.HttpServletRequest;

/** CLI 只用于工作台身份和研发组成员操作；原始路径必须与 MVC 路径完全一致。 */
public final class WorkbenchCliRequestPolicy {
    private WorkbenchCliRequestPolicy() {}

    public static boolean allows(HttpServletRequest request) {
        String path = request.getServletPath();
        if (!request.getRequestURI().equals(request.getContextPath() + path)
                || request.getPathInfo() != null) return false;
        if ("GET".equals(request.getMethod())) {
            return path.equals("/api/workbench/access-context") || path.equals("/api/workbench/member-candidates");
        }
        if (!"PUT".equals(request.getMethod()) && !"DELETE".equals(request.getMethod())) return false;
        String prefix = "/api/workbench/dev-members/";
        if (!path.startsWith(prefix)) return false;
        String id = path.substring(prefix.length());
        if (!id.matches("[1-9][0-9]{0,9}")) return false;
        return Long.parseLong(id) <= Integer.MAX_VALUE;
    }
}
