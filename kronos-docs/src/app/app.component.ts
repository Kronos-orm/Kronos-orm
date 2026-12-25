import {Component, inject, signal} from '@angular/core';
import {takeUntilDestroyed} from '@angular/core/rxjs-interop';
import {NavigationCancel, NavigationEnd, NavigationError, RouteConfigLoadStart, Router, RouterOutlet} from '@angular/router';
import {icpNumber} from './site-config';
import {AppService} from './app.service';

@Component({
    selector: 'app-root',
    imports: [RouterOutlet],
    templateUrl: './app.component.html',
    styleUrl: './app.component.css'
})
export class AppComponent {
    readonly app = inject(AppService);
    readonly icpNumber = icpNumber;
    readonly title = 'Kronos';
    readonly isFetching = signal(false);
    readonly navigationFailed = signal(false);

    constructor() {
        inject(Router).events.pipe(takeUntilDestroyed()).subscribe(event => {
            if (event instanceof RouteConfigLoadStart) this.isFetching.set(true);
            if (event instanceof NavigationEnd || event instanceof NavigationCancel || event instanceof NavigationError) {
                this.isFetching.set(false);
                this.navigationFailed.set(event instanceof NavigationError);
            }
        });
    }
}
