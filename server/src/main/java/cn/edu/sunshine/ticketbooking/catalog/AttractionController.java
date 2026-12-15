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
    private final TicketCalendar calendar;

    private final GalleryService gallery;

    AttractionController(AttractionCatalog catalog, TicketCalendar calendar, GalleryService gallery) {
        this.gallery = gallery;
        this.catalog = catalog;
        this.calendar = calendar;
    }

    @GetMapping("/availability")
    public ResponseEntity<TicketCalendar.Search> availability(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(required = false) String date,
            @RequestParam(defaultValue = "false") String availableOnly,
            @RequestParam(defaultValue = "CODE_ASC") String sort) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(calendar.search(keyword, date, availableOnly, sort));
    }

    @GetMapping("/{code}/calendar")
    public ResponseEntity<TicketCalendar.Month> calendar(@PathVariable String code, @RequestParam String month) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(calendar.month(code, month));
    }

    @GetMapping
    public ResponseEntity<List<AttractionCatalog.Attraction>> search(@RequestParam(defaultValue = "") String keyword) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.search(keyword));
    }

    @GetMapping("/{code}")
    public ResponseEntity<GalleryService.Detail> get(@PathVariable String code) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gallery.detail(code));
    }
}
