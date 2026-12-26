import {Component} from '@angular/core';
import {TestBed} from '@angular/core/testing';
import {RevealIllustrationDirective} from './reveal-illustration.directive';

@Component({imports: [RevealIllustrationDirective], template: '<div kronosReveal></div>'})
class IllustrationHost {}

describe('RevealIllustrationDirective', () => {
    async function render(reducedMotion: boolean) {
        const observer = jasmine.createSpyObj<IntersectionObserver>('observer', ['observe', 'disconnect']);
        const constructor = spyOn(window, 'IntersectionObserver').and.returnValue(observer);
        spyOn(window, 'matchMedia').and.returnValue({matches: reducedMotion} as MediaQueryList);
        const fixture = TestBed.createComponent(IllustrationHost);
        fixture.detectChanges();
        await fixture.whenStable();
        const element: HTMLElement = fixture.nativeElement.querySelector('div');
        return {fixture, element, observer, constructor};
    }

    it('restarts only after fully leaving the viewport, and disconnects on destruction', async () => {
        const {fixture, element, observer, constructor} = await render(false);
        expect(observer.observe).toHaveBeenCalledWith(element);
        const notify = constructor.calls.mostRecent().args[0];
        const visibility = (ratio: number) => {
            notify([{isIntersecting: ratio > 0, intersectionRatio: ratio} as IntersectionObserverEntry], observer);
            return element.classList.contains('arrived');
        };
        expect(visibility(.04)).toBeFalse();
        expect(visibility(.1)).toBeTrue();
        expect(visibility(.03)).toBeTrue();
        expect(visibility(0)).toBeFalse();
        expect(visibility(.2)).toBeTrue();
        fixture.destroy();
        expect(observer.disconnect).toHaveBeenCalledTimes(1);
    });

    it('keeps the illustration static when reduced motion is requested', async () => {
        const {element, constructor} = await render(true);
        expect(constructor).not.toHaveBeenCalled();
        expect(element.classList.contains('arrived')).toBeFalse();
    });
});
