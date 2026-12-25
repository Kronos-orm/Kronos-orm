import {TestBed} from '@angular/core/testing';
import {provideRouter} from '@angular/router';
import {provideNoopAnimations} from '@angular/platform-browser/animations';
import {HomeComponent} from './home.component';
import {AppService} from '../../app.service';
import {provideNgtRenderer} from 'angular-three/dom';

describe('HomeComponent', () => {
    it('updates visible navigation and documentation links when locale changes', async () => {
        const app = {language: 'en'};
        await TestBed.configureTestingModule({imports: [HomeComponent], providers: [
            provideRouter([]), provideNoopAnimations(), provideNgtRenderer(), {provide: AppService, useValue: app}
        ]}).compileComponents();
        const fixture = TestBed.createComponent(HomeComponent); fixture.detectChanges();
        expect(fixture.nativeElement.querySelector('.nav-cta').textContent).toContain('Open docs');
        expect(fixture.nativeElement.querySelector('.nav-cta').getAttribute('href')).toContain('/documentation/en/');
        const migration = () => fixture.nativeElement.querySelector('.install-links a:last-child');
        expect(migration().getAttribute('href')).toContain('/documentation/en/resources/release-notes#upgrade-040-050');
        expect(migration().textContent).toContain('0.5.0 migration guide');
        app.language = 'zh-CN'; fixture.detectChanges();
        expect(fixture.nativeElement.querySelector('.nav-cta').textContent).toContain('打开文档');
        expect(fixture.nativeElement.querySelector('.nav-cta').getAttribute('href')).toContain('/documentation/zh-CN/');
        expect(migration().getAttribute('href')).toContain('/documentation/zh-CN/resources/release-notes#upgrade-040-050');
        expect(migration().textContent).toContain('0.5.0 迁移指南');
        fixture.destroy();
    });
});
