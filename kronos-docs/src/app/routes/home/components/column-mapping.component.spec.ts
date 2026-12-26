/* eslint-disable es-x/no-arrow-functions, es-x/no-async-functions, es-x/no-destructuring, es-x/no-optional-chaining, jest/prefer-importing-jest-globals -- Angular 22 targets ES2022, Jasmine tests. */
import {ComponentFixture, TestBed} from '@angular/core/testing';
import {ColumnMappingComponent} from './column-mapping.component';

describe('ColumnMappingComponent', () => {
    async function render(): Promise<{root: HTMLElement; fixture: ComponentFixture<ColumnMappingComponent>}> {
        await TestBed.configureTestingModule({imports: [ColumnMappingComponent]}).compileComponents();
        const fixture = TestBed.createComponent(ColumnMappingComponent);
        fixture.componentRef.setInput('isZh', false);
        fixture.detectChanges();
        const root: HTMLElement = fixture.nativeElement;
        return {root, fixture};
    }

    it('maps edits to the corresponding column without moving keyboard focus', async () => {
        const {root, fixture} = await render();
        const field = root.querySelectorAll('input')[1];
        field.focus();
        field.value = 'paymentURL';
        field.dispatchEvent(new Event('input'));
        fixture.detectChanges();
        expect(root.querySelector('.selected output')?.textContent).toBe('payment_u_r_l');
        expect(root.querySelector('output')?.textContent).toBe('user_id');
        expect(root.querySelector('.selected input')).toBe(field);
        expect(document.activeElement).toBe(field);
        expect(root.querySelectorAll('.loom g')[1].classList.contains('selected')).toBeTrue();
    });

    it('preserves the input across locale changes, empty edits and leading capitals', async () => {
        const {root, fixture} = await render();
        const field = root.querySelector('input');
        if (!field) throw new Error('Missing editable Kotlin property');
        const edit = (value: string): void => {
            field.value = value;
            field.dispatchEvent(new Event('input'));
            fixture.detectChanges();
        };
        edit(' ');
        expect(root.querySelector('output')?.textContent).toBe('—');
        edit(' OrderID ');
        fixture.componentRef.setInput('isZh', true);
        fixture.detectChanges();
        expect(field.value).toBe(' OrderID ');
        expect(field.getAttribute('aria-label')).toContain('Kotlin 属性');
        expect(root.querySelector('output')?.textContent).toBe('order_i_d');
    });
});
