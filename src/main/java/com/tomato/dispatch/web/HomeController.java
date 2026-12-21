package com.tomato.dispatch.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class HomeController {

    /**
     * Opening the deployment root should show the interactive API docs instead
     * of a bare 404, so reviewers can immediately see the working contract.
     */
    @GetMapping("/")
    public String home() {
        return "redirect:/docs";
    }
}
