package readapi.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Clean, shareable URLs for the pages: each forwards to its static HTML, whose script reads
 * what it needs (e.g. the actor id) from the address. "/" is index.html already.
 */
@Configuration
class PageRoutes implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // Only Wikidata ids (ADR-0046): anything else is a 404, not a page saying "unknown".
        registry.addViewController("/actors/{id:Q\\d{1,12}}").setViewName("forward:/actor.html");
        // Browsers ask for /favicon.ico by default; the icon is an SVG.
        registry.addViewController("/favicon.ico").setViewName("forward:/favicon.svg");
        registry.addViewController("/news").setViewName("forward:/news.html");
        registry.addViewController("/on-this-day").setViewName("forward:/on-this-day.html");
        registry.addViewController("/week").setViewName("forward:/week.html");
        registry.addViewController("/about").setViewName("forward:/about.html");
        registry.addViewController("/privacy").setViewName("forward:/privacy.html");
    }
}
