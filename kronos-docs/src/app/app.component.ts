/* eslint-disable es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-classes, rxjs/macro -- Angular 22 targets ES2022, no Babel macros. */
import {Component, inject, linkedSignal} from '@angular/core';
import {toSignal} from '@angular/core/rxjs-interop';
import {NavigationCancel, NavigationEnd, NavigationError, RouteConfigLoadStart, Router, RouterOutlet} from '@angular/router';
import {filter} from 'rxjs';
import {icpNumber} from './site-config';
import {AppService} from './app.service';

@Component({
    selector: 'app-root',
    imports: [RouterOutlet],
    templateUrl: './app.component.html',
    styleUrl: './app.component.css'
})
export class AppComponent {
    public readonly app = inject(AppService);
    public readonly icpNumber = icpNumber;
    public readonly title = 'Kronos';

    private readonly events$ = inject(Router).events;
    private readonly loadingEvent = toSignal(this.events$.pipe(filter(event =>
        event instanceof RouteConfigLoadStart || event instanceof NavigationEnd ||
        event instanceof NavigationCancel || event instanceof NavigationError
    )));
    private readonly outcome = toSignal(this.events$.pipe(filter(event =>
        event instanceof NavigationEnd || event instanceof NavigationCancel || event instanceof NavigationError
    )));

    public readonly isFetching = linkedSignal(() => this.loadingEvent() instanceof RouteConfigLoadStart);
    // A dismissed alert stays closed until the next completed navigation.
    public readonly navigationFailed = linkedSignal(() => this.outcome() instanceof NavigationError);
}
