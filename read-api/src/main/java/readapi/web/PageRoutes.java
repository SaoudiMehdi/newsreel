package readapi.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * The read API serves no public page: the website is newsreel-web (ADR-0072). What's left
 * is for the operator's dead-letters page (ADR-0059).
 */
@Configuration
class PageRoutes implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // Browsers ask for /favicon.ico by default; the icon is an SVG.
        registry.addViewController("/favicon.ico").setViewName("forward:/favicon.svg");
    }
}
