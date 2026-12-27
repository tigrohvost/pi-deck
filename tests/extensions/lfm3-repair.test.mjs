import assert from "node:assert/strict";
import test from "node:test";
import install from "../../app/src/main/assets/runtime/pideck-adaptive-thinking.ts";
const hash = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452";
function setup({digest=hash, mode="agent", enabled="1", deep=256}={}) {
	Object.assign(process.env,{PIDECK_AGENT_MODE:mode,PIDECK_MODEL_SHA256:digest,
		PIDECK_ADAPTIVE_REASONING_BUDGET:enabled,PIDECK_DEEP_REASONING_BUDGET:String(deep),
		PIDECK_FAST_REASONING_BUDGET:"0",PIDECK_ADAPTIVE_THINKING:"0"});
	const h = {};
	install({on:(k,fn)=>{ h[k]=fn; }});
	h.session_start();
	const select=(text,extra={})=>h.input({text,...extra});
	select("Исправь clamp и запусти тесты");
	const payload = Object.freeze({model:"local",tools:[{function:{name:"read"}}]});
	const budget=(p=payload)=>h.before_provider_request({payload:p})?.reasoning_budget_tokens;
	const result=(toolName,details={},isError=false)=>h.tool_result?.({toolName,isError,details});
	return {h, select, budget, result};
}
test("bound LFM3 changes budget per tool without changing the caller payload",()=>{
	const {budget,result}=setup();
	assert.equal(budget(),0);
	result("read");assert.equal(budget(),96);
	result("pideck_edit_text");assert.equal(budget(),0);
	result("run_tests",{receipt:{status:"passed",exitCode:0}});assert.equal(budget(),0);
});
test("error stays deep across reads until a verified test result",()=>{
	const {budget,result}=setup();
	result("read",{},true); assert.equal(budget(),256);
	result("read");assert.equal(budget(),256);
	result("run_tests",{receipt:{status:"passed",exitCode:1}});assert.equal(budget(),256);
	result("run_tests",{receipt:{status:"passed",exitCode:0}});assert.equal(budget(),0);
});
test("failed or unknown test and unknown tool never force fast",()=>{
	for (const args of [["run_tests",{status:1}],["run_tests"],["bash"],["run_tests",{receipt:{status:"no_tests"}}]]) {
		const {budget,result}=setup();result(...args);assert.equal(budget(),256);
	}
});
test("honor direct user intent, steering, follow-up, new input and session reset",()=>{
	const {h,select,budget,result}=setup();
	select("Подумай глубоко и исправь ошибку");result("read");assert.equal(budget(),256);
	select("Исправь и объясни причину");assert.equal(budget(),256);
	select("Fix the code",{streamingBehavior:"steer"});assert.equal(budget(),256);
	select("[[PI//DECK:ANSWER_RETRY]]\nFix the code");assert.equal(budget(),256);
	select("Исправь без размышлений");result("read",{},true);assert.equal(budget(),0);
	select("Fix this");assert.equal(budget(),0);
	h.session_start();assert.equal(budget(),256);
});
test("no change to other weights, chat, disabled budget or tool-free request",()=>{
	assert.equal(setup({digest:"other"}).budget(),256);
	assert.equal(setup({mode:"chat"}).budget(),0);
	assert.equal(setup({enabled:"0"}).budget(),undefined);
	assert.equal(setup().budget({tools:[]}),256);
	assert.equal(setup().budget({}),256);
});
test("respect a lower configured ceiling",()=>{
	const {budget,result}=setup({deep:40});result("read");assert.equal(budget(),40);
});
