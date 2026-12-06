package cn.edu.sunshine.ticketbooking.catalog;

import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/attractions")
public class AttractionController {
    private final AttractionCatalog catalog;

    AttractionController(AttractionCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping
    public ResponseEntity<List<AttractionCatalog.Attraction>> search(@RequestParam(defaultValue = "") String keyword) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.search(keyword));
    }

    @GetMapping("/{code}")
    public ResponseEntity<AttractionCatalog.Attraction> get(@PathVariable String code) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.get(code));
    }
}
