import {TestBed} from '@angular/core/testing';
import {provideRouter} from '@angular/router';
import {provideNoopAnimations} from '@angular/platform-browser/animations';
import {AppComponent} from './app.component';
import {AppService} from './app.service';

describe('AppComponent', () => {
    beforeEach(async () => {
        await TestBed.configureTestingModule({imports: [AppComponent], providers: [
            provideRouter([]), provideNoopAnimations(), {provide: AppService, useValue: {language: 'en'}}
        ]}).compileComponents();
    });
    it('renders the application router and notification host', () => {
        const fixture = TestBed.createComponent(AppComponent); fixture.detectChanges();
        expect(fixture.componentInstance.title).toBe('Kronos');
        expect(fixture.nativeElement.querySelector('router-outlet')).not.toBeNull();
        fixture.componentInstance.navigationFailed.set(true); fixture.detectChanges();
        expect(fixture.nativeElement.querySelector('[role=alert]').textContent).toContain('Refresh');
        fixture.nativeElement.querySelector('[role=alert] button').click(); fixture.detectChanges();
        expect(fixture.nativeElement.querySelector('[role=alert]')).toBeNull();
        fixture.destroy();
    });
    it('shows the loading indicator only while a route is fetching', () => {
        const fixture = TestBed.createComponent(AppComponent); fixture.detectChanges();
        expect(fixture.nativeElement.querySelector('.route-progress')).toBeNull();
        fixture.componentInstance.isFetching.set(true); fixture.detectChanges();
        expect(fixture.nativeElement.querySelector('.route-progress')).not.toBeNull();
        fixture.destroy();
    });
});
