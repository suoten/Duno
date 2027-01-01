package io.duno.server.api;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Serves the bundled Vue application for registered internal workbench routes. */
@Controller
public class WorkbenchRouteController {
    @GetMapping({"/app", "/app/{*path}"})
    public String workbench() {
        return "forward:/index.html";
    }
}
