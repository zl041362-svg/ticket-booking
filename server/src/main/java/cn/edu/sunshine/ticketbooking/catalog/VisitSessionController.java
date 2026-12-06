package cn.edu.sunshine.ticketbooking.catalog;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/sessions")
public class VisitSessionController {

    private final VisitSessionReader sessions;

    VisitSessionController(VisitSessionReader sessions) {
        this.sessions = sessions;
    }

    @GetMapping("/{code}")
    public VisitSession getSession(@PathVariable String code, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (!VisitSessionCode.isValid(code)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "场次编号格式无效");
        }

        return sessions.findByCode(code)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "场次不存在"));
    }
}
