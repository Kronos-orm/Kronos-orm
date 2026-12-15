import {
    AmbientLight, BufferGeometry, CylinderGeometry, DirectionalLight, Float32BufferAttribute,
    Group, IcosahedronGeometry, Mesh, MeshBasicMaterial, MeshStandardMaterial, PointLight,
    Points, PointsMaterial, Scene, TorusGeometry
} from 'three';

export type UniverseFocus = 'model' | 'operate' | 'query' | 'sync' | 'integrate';
type Position = [number, number, number];

type GraphNode = {id: string; focus: UniverseFocus; position: Position; color: string};
type GraphBeam = {position: Position; rotation: Position; length: number};

const NODES: GraphNode[] = [
    {id: 'entity', focus: 'model', position: [-2.18, 0.94, 0.1], color: '#8bdcff'},
    {id: 'field', focus: 'model', position: [-1.43, -1.31, 0.28], color: '#8bdcff'},
    {id: 'dsl', focus: 'query', position: [1.32, 1.27, 0.22], color: '#ff8bd4'},
    {id: 'sql', focus: 'query', position: [2.33, -0.45, 0.14], color: '#ff8bd4'},
    {id: 'schema', focus: 'sync', position: [0.78, -1.57, 0.4], color: '#5dfdc2'},
    {id: 'mutation', focus: 'operate', position: [-2.34, -0.23, 0.18], color: '#ffc474'},
    {id: 'wrapper', focus: 'integrate', position: [-0.74, 1.75, 0.25], color: '#bba4ff'}
];

function beamBetween(start: Position, end: Position): GraphBeam {
    const dx = end[0] - start[0];
    const dy = end[1] - start[1];
    return {
        position: [(start[0] + end[0]) / 2, (start[1] + end[1]) / 2, (start[2] + end[2]) / 2],
        rotation: [0, 0, -Math.atan2(dx, dy)],
        length: Math.hypot(dx, dy)
    };
}

const BEAMS = [
    beamBetween(NODES[0].position, [0, 0, 0]),
    beamBetween(NODES[1].position, [0, 0, 0]),
    beamBetween([0, 0, 0], NODES[2].position),
    beamBetween(NODES[2].position, NODES[3].position),
    beamBetween([0, 0, 0], NODES[4].position),
    beamBetween([0, 0, 0], NODES[5].position),
    beamBetween([0, 0, 0], NODES[6].position)
];

export type UniverseScene = {
    orbit: Group;
    core: Mesh;
    setFocus: (focus: UniverseFocus) => void;
    dispose: () => void;
};

export function createUniverseScene(scene: Scene): UniverseScene {
    const root = new Group();
    const orbit = new Group();
    root.add(orbit);
    scene.add(root);

    root.add(new AmbientLight('#ffffff', 1.5));
    const sun = new DirectionalLight('#dfff67', 2.4);
    sun.position.set(2, 4, 5);
    root.add(sun);
    const glow = new PointLight('#5dfdc2', 18);
    glow.position.set(-3, 0, 3);
    root.add(glow);

    const starPositions: number[] = [];
    for (let index = 0; index < 78; index++) {
        const angle = index * 2.399963229728653;
        const radius = 1.9 + index % 9 * 0.28;
        starPositions.push(Math.cos(angle) * radius, Math.sin(angle) * radius * 0.63, -1.6 - index % 7 * 0.18);
    }
    const starsGeometry = new BufferGeometry();
    starsGeometry.setAttribute('position', new Float32BufferAttribute(starPositions, 3));
    root.add(new Points(starsGeometry, new PointsMaterial({color: '#b7e9c5', size: 0.035, transparent: true, opacity: 0.65, depthWrite: false})));

    for (const beam of BEAMS) {
        const mesh = new Mesh(
            new CylinderGeometry(0.012, 0.012, beam.length, 5),
            new MeshBasicMaterial({color: '#a8e1ca', transparent: true, opacity: 0.58})
        );
        mesh.position.set(...beam.position);
        mesh.rotation.set(...beam.rotation);
        orbit.add(mesh);
    }

    const core = new Mesh(
        new IcosahedronGeometry(0.67, 2),
        new MeshStandardMaterial({color: '#dfff67', emissive: '#8da52a', emissiveIntensity: 0.48, metalness: 0.45, roughness: 0.32})
    );
    orbit.add(core);
    orbit.add(new Mesh(new IcosahedronGeometry(0.93, 1), new MeshBasicMaterial({color: '#dfff67', wireframe: true, transparent: true, opacity: 0.36})));
    const ringA = new Mesh(new TorusGeometry(1.35, 0.012, 6, 100), new MeshBasicMaterial({color: '#5dfdc2', transparent: true, opacity: 0.75}));
    ringA.rotation.set(0.35, 0.24, 0.45);
    orbit.add(ringA);
    const ringB = new Mesh(new TorusGeometry(1.72, 0.009, 6, 100), new MeshBasicMaterial({color: '#dfff67', transparent: true, opacity: 0.48}));
    ringB.rotation.set(-0.48, -0.28, -0.72);
    orbit.add(ringB);

    const nodeMaterials: {focus: UniverseFocus; color: string; orb: MeshStandardMaterial; ring: MeshBasicMaterial}[] = [];
    for (const node of NODES) {
        const holder = new Group();
        holder.position.set(...node.position);
        const orb = new MeshStandardMaterial({color: node.color, emissive: node.color, emissiveIntensity: 0.48, metalness: 0.3, roughness: 0.36});
        holder.add(new Mesh(new IcosahedronGeometry(0.16, 1), orb));
        const ring = new MeshBasicMaterial({color: node.color, transparent: true, opacity: 0.38});
        const ringMesh = new Mesh(new TorusGeometry(0.3, 0.009, 5, 42), ring);
        ringMesh.rotation.set(0.3, 0.3, 0);
        holder.add(ringMesh);
        orbit.add(holder);
        nodeMaterials.push({focus: node.focus, color: node.color, orb, ring});
    }

    return {
        orbit,
        core,
        setFocus: focus => {
            for (const node of nodeMaterials) {
                const active = focus === node.focus;
                const color = active ? '#dfff67' : node.color;
                node.orb.color.set(color);
                node.orb.emissive.set(color);
                node.orb.emissiveIntensity = active ? 1.6 : 0.48;
                node.ring.color.set(color);
                node.ring.opacity = active ? 0.9 : 0.38;
            }
        },
        dispose: () => {
            root.traverse(object => {
                if (object instanceof Mesh || object instanceof Points) {
                    object.geometry.dispose();
                    const materials = Array.isArray(object.material) ? object.material : [object.material];
                    materials.forEach(material => material.dispose());
                }
            });
            scene.remove(root);
        }
    };
}
