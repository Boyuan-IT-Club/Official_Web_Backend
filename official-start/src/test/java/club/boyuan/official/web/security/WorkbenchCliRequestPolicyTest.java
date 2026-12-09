package club.boyuan.official.web.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class WorkbenchCliRequestPolicyTest {
    @ParameterizedTest
    @ValueSource(strings = {"1", "42", "2147483647"})
    void permitsOnlyPositiveIntegerMemberIds(String id) {
        assertTrue(WorkbenchCliRequestPolicy.allows(request("PUT", "/api/workbench/dev-members/" + id)));
        assertTrue(WorkbenchCliRequestPolicy.allows(request("DELETE", "/api/workbench/dev-members/" + id)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "+1", "01", "2147483648", "99999999999", "1/", "1;x=2", "%31"})
    void rejectsNonCanonicalOrOverflowingIds(String id) {
        assertFalse(WorkbenchCliRequestPolicy.allows(request("PUT", "/api/workbench/dev-members/" + id)));
    }

    @Test void supportsExactContextPathWithoutAcceptingDecodedUriMismatch() {
        var request = request("GET", "/api/workbench/access-context");
        request.setContextPath("/official");
        request.setRequestURI("/official/api/workbench/access-context");
        assertTrue(WorkbenchCliRequestPolicy.allows(request));
        request.setRequestURI("/official/api/workbench/access%2dcontext");
        assertFalse(WorkbenchCliRequestPolicy.allows(request));
    }

    private static MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return request;
    }
}
