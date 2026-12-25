/* eslint-disable es-x/no-array-prototype-map, es-x/no-arrow-functions, es-x/no-rest-spread-properties, jest/prefer-importing-jest-globals, lodash/prefer-lodash-method -- Angular 22 targets ES2022, native platform APIs, Jasmine tests. */
import {compareLatency} from './benchmark-overview.component';

describe('Homepage benchmark', () => {
    const a = {Kronos: 4, Jimmer: 6, Ktorm: 12};
    const b = {Kronos: 8, Jimmer: 3, Ktorm: 10};

    it('uses the same scale and determines the minimum independently for each database', () => {
        const rows = compareLatency(a, b);
        expect(rows.map(row => row.name)).toEqual(['Kronos', 'Ktorm', 'Jimmer']);
        expect(rows[0].values[0].fastest).toBeTrue();
        expect(rows[0].values[1].fastest).toBeFalse();
        expect(rows[2].values[1]).toEqual({time: '3.00', width: 25, fastest: true});
    });

    it('renders Exposed only for comparable measurements on both engines', () => {
        const mysql = {...a, Exposed: 9};
        expect(compareLatency(mysql, b).length).toBe(3);
        const rows = compareLatency(mysql, {...b, Exposed: 2});
        expect(rows[3].name).toBe('Exposed');
        expect(rows[3].values[1].fastest).toBeTrue();
    });

    it('excludes incomplete or invalid pairs without changing the scale or breaking ties', () => {
        const rows = compareLatency(
            {Kronos: 4, Ktorm: 4, Jimmer: 500, Exposed: Number.POSITIVE_INFINITY},
            {Kronos: 8, Ktorm: 6, Jimmer: 0, Exposed: 1}
        );
        expect(rows.map(row => row.name)).toEqual(['Kronos', 'Ktorm']);
        expect(rows[0].values[0]).toEqual({time: '4.00', width: 50, fastest: true});
        expect(rows[1].values[0].fastest).toBeTrue();
        expect(compareLatency({Kronos: -1, Ktorm: Number.NaN}, b)).toEqual([]);
    });
});
