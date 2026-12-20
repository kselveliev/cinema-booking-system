package com.cinema.moviesearch.service;

import com.cinema.moviesearch.client.ReservationAvailabilityClient;
import com.cinema.moviesearch.config.CacheProperties;
import com.cinema.moviesearch.dto.ScreeningSeatsDto;
import com.cinema.moviesearch.exception.DownstreamUnavailableException;
import com.cinema.moviesearch.exception.ServiceOverloadedException;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Seat availability for browsing. Eventually consistent on purpose:
 * <ul>
 *   <li>a ~2 s fresh cache absorbs read bursts on hot screenings;</li>
 *   <li>a longer-lived "last known good" copy is served (marked stale) if the reservation service is down.</li>
 * </ul>
 * Neither cache can cause a double booking: holds are decided by a conditional UPDATE in PostgreSQL.
 */
@Service
public class AvailabilityService {

    private static final Logger log = LoggerFactory.getLogger(AvailabilityService.class);

    private final ReservationAvailabilityClient client;
    private final CacheAside cache;
    private final CacheProperties props;

    public AvailabilityService(ReservationAvailabilityClient client, CacheAside cache, CacheProperties props) {
        this.client = client;
        this.cache = cache;
        this.props = props;
    }

    public ScreeningSeatsDto seatsFor(UUID screeningId) {
        try {
            return cache.get("avail:" + screeningId, props.availabilityTtl(), cache.type(ScreeningSeatsDto.class), () -> {
                ScreeningSeatsDto fresh = client.fetch(screeningId);
                cache.put("avail:stale:" + screeningId, fresh, props.availabilityStaleTtl());
                return fresh;
            });
        } catch (RuntimeException e) { // downstream failure, open breaker, or shed load
            Optional<ScreeningSeatsDto> stale = cache.peek("avail:stale:" + screeningId, cache.type(ScreeningSeatsDto.class));
            if (stale.isPresent()) {
                log.warn("Serving stale availability for screening {}: {}", screeningId, e.toString());
                return stale.get().asStale();
            }
            if (e instanceof ServiceOverloadedException overloaded) {
                throw overloaded;
            }
            throw new DownstreamUnavailableException("Seat availability temporarily unavailable", e);
        }
    }
}
