/* eslint-disable es-x/no-arrow-functions, jest/prefer-importing-jest-globals -- Angular 22 targets ES2022, Jasmine tests. */
import {HttpClient, provideHttpClient} from '@angular/common/http';
import {HttpTestingController, provideHttpClientTesting} from '@angular/common/http/testing';
import {TestBed} from '@angular/core/testing';
import {provideRouter, Router} from '@angular/router';
import {AppService} from '../../app.service';
import {DocSearchEngine} from '../../doc-search-engine';
import {SiteSearchComponent} from './site-search.component';

describe('Site search', () => {
    it('opens on demand, discards stale responses and visits the active document', () => {
        const search = jasmine.createSpy('search').and.callFake((query: string) =>
            TestBed.inject(HttpClient).get('/search/' + query));
        TestBed.configureTestingModule({imports: [SiteSearchComponent], providers: [
            provideHttpClient(), provideHttpClientTesting(), provideRouter([]), {provide: AppService, useValue: {language: 'en'}},
            {provide: DocSearchEngine, useValue: {search}}
        ]});
        const nav = spyOn(TestBed.inject(Router), 'navigateByUrl').and.resolveTo(true);
        const fixture = TestBed.createComponent(SiteSearchComponent);
        fixture.detectChanges();
        const dialog = fixture.componentInstance;
        document.dispatchEvent(new KeyboardEvent('keydown', {key: 'k', ctrlKey: true}));
        expect(dialog.sheet.nativeElement.open).toBeTrue();
        expect(search).not.toHaveBeenCalled();
        const http = TestBed.inject(HttpTestingController);
        dialog.search('ide');
        const previous = http.expectOne('/search/ide');
        dialog.search('idea');
        expect(previous.cancelled).toBeTrue();
        http.expectOne('/search/idea').flush([
            {index: {title: 'OpenIDEA', route: '/documentation/en/resources/openidea'}},
            {index: {title: 'KEFS', route: '/documentation/en/resources/kefs'}}
        ]);
        http.verify();
        fixture.detectChanges();
        dialog.move(new KeyboardEvent('keydown', {key: 'ArrowDown'}));
        dialog.move(new KeyboardEvent('keydown', {key: 'Enter'}));
        expect(nav).toHaveBeenCalledWith('/documentation/en/resources/kefs');
        expect(dialog.sheet.nativeElement.open).toBeFalse();
        fixture.destroy();
    });
});
