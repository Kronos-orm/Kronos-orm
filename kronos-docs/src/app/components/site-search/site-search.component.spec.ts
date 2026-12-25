import {TestBed} from '@angular/core/testing';
import {provideRouter, Router} from '@angular/router';
import {of, Subject} from 'rxjs';
import {AppService} from '../../app.service';
import {DocSearchEngine} from '../../doc-search-engine';
import {SiteSearchComponent} from './site-search.component';

describe('Site search', () => {
    it('opens on demand, discards stale responses and visits the active document', () => {
        const slow = new Subject<never[]>();
        const search = jasmine.createSpy('search').and.returnValues(slow, of([
            {index: {title: 'OpenIDEA', route: '/documentation/en/resources/openidea'}},
            {index: {title: 'KEFS', route: '/documentation/en/resources/kefs'}}
        ]));
        TestBed.configureTestingModule({imports: [SiteSearchComponent], providers: [
            provideRouter([]), {provide: AppService, useValue: {language: 'en'}},
            {provide: DocSearchEngine, useValue: {search}}
        ]});
        const nav = spyOn(TestBed.inject(Router), 'navigateByUrl').and.resolveTo(true);
        const fixture = TestBed.createComponent(SiteSearchComponent);
        fixture.detectChanges();
        const dialog = fixture.componentInstance;
        document.dispatchEvent(new KeyboardEvent('keydown', {key: 'k', ctrlKey: true}));
        expect(dialog.sheet.nativeElement.open).toBeTrue();
        expect(search).not.toHaveBeenCalled();
        dialog.search('ide');
        dialog.search('idea');
        slow.next([]);
        fixture.detectChanges();
        dialog.move(new KeyboardEvent('keydown', {key: 'ArrowDown'}));
        dialog.move(new KeyboardEvent('keydown', {key: 'Enter'}));
        expect(nav).toHaveBeenCalledWith('/documentation/en/resources/kefs');
        expect(dialog.sheet.nativeElement.open).toBeFalse();
        fixture.destroy();
    });
});
