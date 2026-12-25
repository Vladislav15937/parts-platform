import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { IncomesScreen } from './IncomesScreen';
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
for (const condition of ['REFURBISHED', null]) {
 it(`состояние ${condition} не подменяется группой Б/У`, async () => {
  vi.stubGlobal('fetch', vi.fn(async (input: unknown) => {
   const u=String(input);
   return new Response(JSON.stringify(u.includes('/incomes?') ? {
    rows:[{id:41,number:41,status:'DONE',deleted:false,createdAt:'2026-10-16T10:27:00Z',completedAt:'2026-10-16T11:00:00Z',supply:null,warehouse:'Склад',amount:0,note:null,lines:1}],
    counts:{drafts:0,done:1,cancelled:0,all:1},more:false
   } : {id:41,number:41,status:'DONE',deleted:false,createdAt:'2026-10-16T10:27:00Z',completedAt:'2026-10-16T11:00:00Z',supplyId:null,supply:null,warehouseId:3,warehouse:'Склад',note:null,amount:0,overhead:0,
    lines:[{partId:100,number:500,publicCode:'A1',title:'Фара для проверки',condition,qty:1,cost:0,overhead:0}],history:[]}),{status:200,headers:{'Content-Type':'application/json'}});
  }));
  render(<IncomesScreen reference={{loadedAt:new Date().toISOString(),warehouses:[],supplies:[],donors:[],partNames:[]}} onSupplyAdded={()=>{}} seesMoney />);
  fireEvent.click(await screen.findByText('№ 41'));
  await screen.findByText('Фара для проверки');
  if (condition === 'REFURBISHED') expect(screen.getByRole('heading', { name: 'восстановленная' })).toBeTruthy();
  else expect(document.querySelectorAll('h4')).toHaveLength(0);
  expect(screen.queryByRole('heading',{name:'Б/У товары'}), 'законное состояние '+condition+' ошибочно показано как Б/У').toBeNull();
 });
}
